package dev.kento.data.media

import dev.kento.core.text.tr
import dev.kento.data.db.RequestBilling
import dev.kento.data.net.ProviderIssue
import dev.kento.data.net.Usage
import dev.kento.data.net.forConnection
import dev.kento.data.net.validBase
import dev.kento.data.settings.Settings
import dev.kento.llm.ConnectionProxy
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.util.concurrent.TimeUnit

internal fun voiceUrl(base: String): HttpUrl {
    if (!validBase(base)) throw ProviderIssue(tr("Введите HTTPS или локальный HTTP-адрес"))
    return base.trim().trimEnd('/').toHttpUrlOrNull() ?: throw ProviderIssue(tr("Введите HTTPS или локальный HTTP-адрес"))
}

internal fun OkHttpClient.voiceClient(proxy: ConnectionProxy?) = forConnection(proxy).newBuilder()
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()

/** A billed POST cannot be replayed, including by OkHttp's follow-up handling for a 503 with Retry-After: 0. */
internal fun RequestBody.singleUse() = object : RequestBody() {
    override fun contentType() = this@singleUse.contentType()
    override fun contentLength() = this@singleUse.contentLength()
    override fun writeTo(sink: BufferedSink) = this@singleUse.writeTo(sink)
    override fun isOneShot() = true
}

/** Closing the sheet must abort both a blocked connect and a read waiting for the next PCM packet. */
internal suspend fun <T> Call.voiceResponse(use: suspend (Response) -> T): T = coroutineScope {
    val abort = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { this@voiceResponse.cancel() }
    }
    try { withContext(Dispatchers.IO) { ensureActive(); execute().use { use(it) } } }
    finally { abort.cancel() }
}

internal suspend fun recordVoice(connection: String, model: String, kind: String, chat: String, usage: Usage? = null) {
    withContext(NonCancellable) {
        RequestBilling.media(connection, model, kind, usage ?: Usage(requests = 1, unpriced = 1), chat)
    }
}

/** OpenAI-compatible speech. PCM flows directly to the speaker, never to a temporary file. */
class SpeechOutput(private val client: OkHttpClient = defaultClient) {
    companion object {
        private val defaultClient by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS).build() }
    }

    suspend fun read(connection: Settings, text: String, voice: String, chat: String = "",
        accept: suspend (ByteArray) -> Unit) {
        require(text.isNotBlank() && text.length <= 4096)
        if (connection.needsReview) throw ProviderIssue(tr("Сначала подтвердите адрес подключения"))
        val url = voiceUrl(connection.baseUrl.trimEnd('/').removeSuffix("/audio/speech"))
            .newBuilder().addPathSegments("audio/speech").build()
        val body = buildJsonObject {
            put("model", connection.model.trim()); put("input", text)
            put("voice", voice.trim().ifBlank { "alloy" }); put("response_format", "pcm")
        }.toString().toRequestBody("application/json".toMediaType()).singleUse()
        val request = Request.Builder().url(url).post(body)
            .apply { if (connection.apiKey.isNotBlank()) header("Authorization", "Bearer " + connection.apiKey.trim()) }
            .build()
        RequestBilling.checkMedia(null)
        client.voiceClient(connection.proxy).newCall(request).voiceResponse { response ->
            if (!response.isSuccessful) throw ProviderIssue(tr("Озвучка: ошибка HTTP {0}", response.code), response.code)
            recordVoice(connection.id, connection.model, "tts", chat)
            val audio = response.body ?: throw ProviderIssue(tr("Сервис не вернул звук PCM."))
            val format = audio.contentType()
            if (format != null && format.subtype !in setOf("pcm", "x-pcm", "octet-stream", "l16"))
                throw ProviderIssue(tr("Сервис не вернул звук PCM."))
            var total = 0
            val stream = audio.byteStream()
            // TCP reads can end midway through a 16-bit little-endian sample.
            val buffer = ByteArray(8_192)
            var carry = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = stream.read(buffer, carry, buffer.size - carry)
                if (read == -1) break
                val count = read + carry
                carry = count % 2
                total += read
                if (total > 48_000 * 1200) throw ProviderIssue(tr("Слишком длинная аудиозапись."))
                if (count > 1) accept(buffer.copyOf(count - carry))
                if (carry == 1) buffer[0] = buffer[count - 1]
            }
            if (total == 0 || carry != 0) throw ProviderIssue(tr("Сервис не вернул звук PCM."))
        }
    }
}
