package dev.kento.data.net

import dev.kento.core.text.tr

import dev.kento.data.settings.ImageEndpoint
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromStream
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSource
import okio.buffer
import java.io.File
import java.io.FilterOutputStream
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.TimeUnit

private const val IMAGE_BYTES = 32L * 1024 * 1024
private const val JSON_BYTES = IMAGE_BYTES * 4 / 3 + 1024 * 1024
data class ImageReference(val file: File, val mime: String)

@Serializable private data class ImageReply(val data: List<ImageItem>? = null, val ou: ImageBill? = null,
    val usage: JsonObject? = null, val usageMetadata: JsonObject? = null, val candidates: List<ImageCandidate> = emptyList())
@Serializable private data class ImageCandidate(val content: GeneratedContent? = null)
@Serializable private data class GeneratedContent(val parts: List<GeneratedPart> = emptyList())
@Serializable private data class GeneratedPart(val inlineData: ImageBlob? = null, val inline_data: ImageBlob? = null,
    val thought: Boolean = false)
@Serializable private data class ImageBlob(val data: String = "", val mimeType: String? = null, val mime_type: String? = null)
@Serializable private data class ImageItem(val b64_json: String? = null, val url: String? = null)
/** OpenUncensored reports what the call cost and how many pictures failed. */
@Serializable private data class ImageBill(val cost_usd: Double? = null, val images_failed: Int? = null)

private fun ResponseBody.limited(limit: Long): InputStream = object : ForwardingSource(source()) {
    private var total = 0L
    override fun read(sink: Buffer, byteCount: Long): Long {
        val count = super.read(sink, byteCount)
        if (count > 0) total += count
        if (total > limit) throw ProviderIssue(tr("Ответ провайдера превышает допустимый размер"))
        return count
    }
}.buffer().inputStream()

/**
 * Native image APIs. Request shapes differ per connection, but every billable POST is one-shot.
 * Only inline image data is accepted; a response URL never causes a request to a different origin.
 */
class ImageApi internal constructor(client: OkHttpClient, private val base: () -> String = { dev.kento.data.settings.OPENUNCENSORED_URL }) {
    // Image calls may take up to four minutes on the provider's side.
    private val http = client.newBuilder().readTimeout(5, TimeUnit.MINUTES).callTimeout(6, TimeUnit.MINUTES)
        .retryOnConnectionFailure(false).followRedirects(false).build()

    private fun request(endpoint: ImageEndpoint, route: String): Request.Builder {
        val address = if (endpoint.baseUrl == dev.kento.data.settings.OPENUNCENSORED_URL && endpoint.provider == "openuncensored") base()
            else endpoint.baseUrl
        if (!validBase(address) || (endpoint.provider != "openuncensored" && address == dev.kento.data.settings.OPENUNCENSORED_URL))
            throw ProviderIssue(tr("Проверьте адрес подключения для изображений"))
        return Request.Builder().url((address.trimEnd('/') + "/" + route).toHttpUrl()).apply {
            endpoint.apiKey.trim().takeIf(String::isNotEmpty)?.let {
                if (endpoint.provider == "gemini") header("x-goog-api-key", it) else header("Authorization", "Bearer $it")
            }
        }
    }

    private suspend fun <T> execute(endpoint: ImageEndpoint, req: Request, read: suspend (Response) -> T): T = coroutineScope {
        val call = http.forConnection(endpoint.proxy).newCall(req)
        val cancellation = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            withContext(Dispatchers.IO) {
                try { call.execute().use { read(it) } }
                catch (e: java.io.IOException) { currentCoroutineContext().ensureActive(); throw e }
            }
        } finally { cancellation.cancel() }
    }

    private fun Response.checked(): ResponseBody {
        if (isSuccessful) return body ?: throw ProviderIssue(tr("Провайдер вернул пустой ответ"))
        val raw = runCatching { peekBody(16_384).string() }.getOrDefault("")
        val reason = codeReason(errorCode(raw)) ?: when (code) {
            401, 403 -> tr("Проверьте API-ключ")
            402 -> tr("Недостаточно средств на счёте API")
            404, 405 -> tr("Модель изображений недоступна")
            400, 413, 422 -> tr("Провайдер отклонил параметры, промпт или формат референса")
            429 -> tr("Достигнут лимит запросов провайдера")
            else -> tr("Провайдер не смог обработать запрос изображения")
        }
        // The provider's own explanation says what exactly is wrong (model, size, balance, format).
        val detail = runCatching { errorDetail(raw, sentKey() ?: request.header("x-goog-api-key")) }.getOrNull()
        throw ProviderIssue("$reason (HTTP $code)" + (detail?.let { ": $it" } ?: ""), code)
    }

    suspend fun models(endpoint: ImageEndpoint): List<ImageModel> {
        val path = when (endpoint.provider) {
            "openuncensored", "openrouter" -> "images/models"
            "openai" -> "models"
            "gemini" -> "models?pageSize=1000"
            else -> throw ProviderIssue(tr("Подключение не поддерживает генерацию изображений"))
        }
        return execute(endpoint, request(endpoint, path).build()) {
            imageCatalog(endpoint.provider, it.checked().limited(12L * 1024 * 1024).bufferedReader().readText())
        }
    }

    /**
     * Creates one picture into [target]. Returns a provider-confirmed charge only. [record] also receives
     * estimates and token counts. Account for a completed request even if its image cannot be decoded.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    suspend fun create(endpoint: ImageEndpoint, model: ImageModel, prompt: String, refs: List<ImageReference>,
        target: File, record: suspend (Usage) -> Unit = {}): Double? {
        if (prompt.isBlank() || !model.accepts(refs.size)) throw ProviderIssue(tr("Проверьте описание и число референсов для выбранной модели"))
        val editing = refs.isNotEmpty()
        val path = when (endpoint.provider) {
            "openai", "openuncensored" -> if (editing) "images/edits" else "images/generations"
            "gemini" -> {
                if (!model.id.matches(Regex("[A-Za-z0-9._-]{1,128}"))) throw ProviderIssue(tr("Модель изображений недоступна"))
                "models/" + model.id + ":generateContent"
            }
            "openrouter" -> "images"
            else -> throw ProviderIssue(tr("Подключение не поддерживает генерацию изображений"))
        }
        val body = if (editing && endpoint.provider == "openai") imageForm(model, prompt, refs)
            else imageBody(model, prompt, refs, endpoint.provider)
        // Never replay a billable POST, including after an HTTP follow-up from OkHttp.
        val once = object : RequestBody() {
            override fun isOneShot() = true
            override fun contentType() = body.contentType()
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        }
        return execute(endpoint, request(endpoint, path).post(once).build()) { response ->
            val reply = wireJson.decodeFromStream<ImageReply>(response.checked().limited(JSON_BYTES))
            val item = reply.data?.firstOrNull()
            val encoded = if (endpoint.provider != "gemini") item?.b64_json else reply.candidates.asSequence()
                .flatMap { it.content?.parts.orEmpty().asSequence() }.filterNot { it.thought }
                .mapNotNull { it.inlineData ?: it.inline_data }
                .firstOrNull { (it.mimeType ?: it.mime_type)?.startsWith("image/") == true }?.data
            val url = item?.url
            val bill = imageUsage(endpoint, model, refs.size, reply.usage, reply.usageMetadata, reply.ou?.cost_usd)
            if (!encoded.isNullOrBlank() || url?.startsWith("data:image/") == true || bill.precise ||
                reply.usage != null || reply.usageMetadata != null) record(bill)
            when {
                !encoded.isNullOrBlank() -> decode(encoded, 0, target)
                url?.startsWith("data:image/") == true && ";base64," in url.take(100) -> decode(url, url.indexOf(',') + 1, target)
                else -> throw ProviderIssue(tr("Модель не вернула изображение"))
            }
            bill.charged.takeIf { bill.precise }
        }
    }

    private fun decode(value: String, start: Int, target: File) {
        // Decode in aligned blocks so a large result never needs a second full-size byte array.
        try {
            target.outputStream().buffered().use { out ->
                val block = StringBuilder(8192)
                var size = 0L
                fun flushBlock() {
                    val bytes = Base64.getDecoder().decode(block.toString())
                    size += bytes.size
                    if (size > IMAGE_BYTES) throw ProviderIssue(tr("Изображение больше 32 МиБ"))
                    out.write(bytes)
                    block.setLength(0)
                }
                for (i in start until value.length) {
                    val c = value[i]
                    if (!c.isWhitespace()) block.append(c)
                    if (block.length == 8192) flushBlock()
                }
                if (block.isNotEmpty()) flushBlock()
            }
        } catch (_: IllegalArgumentException) { throw ProviderIssue(tr("Провайдер вернул повреждённый Base64")) }
    }
}

/** `{"model", "n": 1, "prompt", "images": [data URLs]}`, streamed so a large reference is never held as one string. */
private fun imageForm(model: ImageModel, prompt: String, refs: List<ImageReference>): RequestBody =
    MultipartBody.Builder().setType(MultipartBody.FORM)
        .addFormDataPart("model", model.id).addFormDataPart("prompt", prompt).apply {
            refs.forEachIndexed { i, ref ->
                if (ref.mime !in setOf("image/jpeg", "image/png", "image/webp")) throw ProviderIssue(tr("Для правки выберите PNG, JPEG или WebP"))
                addFormDataPart("image[]", "ref-$i." + ref.mime.substringAfter('/'), ref.file.asRequestBody(ref.mime.toMediaType()))
            }
        }.build()

internal fun imageBody(model: ImageModel, prompt: String, refs: List<ImageReference>, provider: String = "openuncensored"): RequestBody = object : RequestBody() {
    override fun contentType() = "application/json".toMediaType()
    override fun writeTo(sink: BufferedSink) {
        fun reference(ref: ImageReference) {
            when (provider) {
                "gemini" -> sink.writeUtf8("{\"inline_data\":{\"mime_type\":" + JsonPrimitive(ref.mime) + ",\"data\":\"")
                "openrouter" -> sink.writeUtf8("{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:${ref.mime};base64,")
                else -> sink.writeUtf8("\"data:${ref.mime};base64,")
            }
            val stream = object : FilterOutputStream(sink.outputStream()) {
                override fun close() = flush()
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            }
            Base64.getEncoder().wrap(stream).use { encoded -> ref.file.inputStream().use { it.copyTo(encoded) } }
            sink.writeUtf8(if (provider == "openrouter" || provider == "gemini") "\"}}" else "\"")
        }
        if (provider == "gemini") {
            sink.writeUtf8("{\"contents\":[{\"parts\":[{\"text\":" + JsonPrimitive(prompt) + "}")
            for (ref in refs) { sink.writeUtf8(","); reference(ref) }
            sink.writeUtf8("]}],\"generationConfig\":{\"responseModalities\":[\"TEXT\",\"IMAGE\"]}}")
            return
        }
        sink.writeUtf8("{\"model\":${JsonPrimitive(model.id)},\"n\":1,\"prompt\":${JsonPrimitive(prompt)}")
        if (provider == "openrouter") sink.writeUtf8(",\"response_format\":\"b64_json\"")
        if (refs.isNotEmpty()) {
            sink.writeUtf8(if (provider == "openrouter") ",\"input_references\":[" else ",\"images\":[")
            refs.forEachIndexed { i, ref -> if (i > 0) sink.writeUtf8(","); reference(ref) }
            sink.writeUtf8("]")
        }
        sink.writeUtf8("}")
    }
}
