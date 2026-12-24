package dev.kento.data.media

import dev.kento.core.text.tr
import dev.kento.data.db.RequestBilling
import dev.kento.data.net.ProviderIssue
import dev.kento.data.net.Usage
import dev.kento.data.settings.Settings
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import okhttp3.*
import okio.ByteString
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Only named audio events cross the wire boundary. Provider errors may echo headers and are never shown raw. */
sealed interface VoiceEvent {
    data object Ready : VoiceEvent
    data class Samples(val pcm: ByteArray, val item: String = "", val part: Int = 0) : VoiceEvent
    data class Transcript(val text: String) : VoiceEvent
    data object Interrupted : VoiceEvent
    data class TurnEnd(val usage: Usage? = null) : VoiceEvent
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.longOrNull ?: 0L
private fun unavailable(): Nothing = throw ProviderIssue(tr("Голосовое соединение прервалось. Проверьте адрес, ключ и модель."))

internal class RealtimeProtocol(private val connection: Settings, private val voice: String) {
    private val google = connection.provider == "gemini"
    val sampleRate = if (google) 16_000 else 24_000

    fun request(): Request {
        if (connection.needsReview) throw ProviderIssue(tr("Сначала подтвердите адрес подключения"))
        val base = voiceUrl(connection.baseUrl)
        val model = connection.model.trim()
        if (model.isEmpty()) throw ProviderIssue(tr("Выберите голосовую модель в настройках."))
        val builder = Request.Builder()
        if (google) {
            // Keep any proxy prefix but replace the REST version segment with the Live route.
            val url = base.newBuilder()
            if (base.pathSegments.last() in setOf("v1beta", "v1alpha", "v1"))
                url.removePathSegment(base.pathSize - 1)
            builder.url(url.addPathSegments("ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent").build())
            if (connection.apiKey.isNotBlank()) builder.header("x-goog-api-key", connection.apiKey.trim())
        } else {
            val url = base.newBuilder()
            if (base.pathSegments.last() != "realtime") url.addPathSegment("realtime")
            builder.url(url.addQueryParameter("model", model).build())
            if (connection.apiKey.isNotBlank()) builder.header("Authorization", "Bearer " + connection.apiKey.trim())
        }
        return builder.build()
    }

    fun setup() = buildJsonObject {
        if (google) {
            putJsonObject("setup") {
                put("model", "models/" + connection.model.trim().removePrefix("models/"))
                putJsonObject("generationConfig") {
                    putJsonArray("responseModalities") { add("AUDIO") }
                    if (voice.isNotBlank()) putJsonObject("speechConfig") {
                        putJsonObject("voiceConfig") {
                            putJsonObject("prebuiltVoiceConfig") { put("voiceName", voice.trim()) }
                        }
                    }
                }
                putJsonObject("outputAudioTranscription") {}
            }
        } else {
            put("type", "session.update")
            putJsonObject("session") {
                put("type", "realtime")
                putJsonArray("output_modalities") { add("audio") }
                putJsonObject("audio") {
                    putJsonObject("input") {
                        putJsonObject("format") { put("type", "audio/pcm"); put("rate", 24_000) }
                        putJsonObject("turn_detection") {
                            put("type", "server_vad"); put("create_response", true); put("interrupt_response", true)
                        }
                    }
                    putJsonObject("output") {
                        putJsonObject("format") { put("type", "audio/pcm"); put("rate", 24_000) }
                        if (voice.isNotBlank()) put("voice", voice.trim())
                    }
                }
            }
        }
    }.toString()

    fun input(pcm: ByteArray): String {
        require(pcm.isNotEmpty() && pcm.size % 2 == 0)
        val data = Base64.getEncoder().encodeToString(pcm)
        return buildJsonObject {
            if (google) putJsonObject("realtimeInput") {
                putJsonObject("audio") { put("mimeType", "audio/pcm;rate=16000"); put("data", data) }
            } else {
                put("type", "input_audio_buffer.append")
                put("audio", data)
            }
        }.toString()
    }

    fun truncate(item: String, part: Int, playedMs: Int): String? {
        if (google || item.isBlank()) return null
        return buildJsonObject {
            put("type", "conversation.item.truncate"); put("item_id", item)
            put("content_index", part.coerceAtLeast(0)); put("audio_end_ms", playedMs.coerceAtLeast(0))
        }.toString()
    }

    private var googleUsage: Usage? = null

    private fun decode(value: String?): ByteArray? {
        if (value.isNullOrBlank()) return null
        return Base64.getDecoder().decode(value).also { if (it.size % 2 != 0) unavailable() }
    }

    private fun JsonObject.toUsage(): Usage = Usage(
        input = number(if (google) "promptTokenCount" else "input_tokens"),
        output = number(if (google) "candidatesTokenCount" else "output_tokens"),
        cached = if (google) number("cachedContentTokenCount")
            else (get("input_token_details") as? JsonObject)?.number("cached_tokens") ?: 0L,
        reasoning = number("thoughtsTokenCount"), requests = 1, unpriced = 1
    )

    fun parse(raw: String): List<VoiceEvent> = try {
        val root = Json.parseToJsonElement(raw).jsonObject
        if ("error" in root || root.string("type") == "error") unavailable()
        buildList {
            if (google) {
                if ("setupComplete" in root) add(VoiceEvent.Ready)
                (root["usageMetadata"] as? JsonObject)?.let { googleUsage = it.toUsage() }
                val content = root["serverContent"] as? JsonObject ?: return@buildList
                if (content["interrupted"] == JsonPrimitive(true)) add(VoiceEvent.Interrupted)
                val parts = (content["modelTurn"] as? JsonObject)?.get("parts") as? JsonArray
                parts?.forEach { part ->
                    val audio = (part as? JsonObject)?.get("inlineData") as? JsonObject ?: return@forEach
                    if (audio.string("mimeType")?.startsWith("audio/pcm") == true)
                        decode(audio.string("data"))?.let { add(VoiceEvent.Samples(it)) }
                }
                (content["outputTranscription"] as? JsonObject)?.string("text")?.let { add(VoiceEvent.Transcript(it)) }
                if (content["turnComplete"] == JsonPrimitive(true)) {
                    add(VoiceEvent.TurnEnd(googleUsage))
                    googleUsage = null
                }
            } else {
                when (root.string("type")) {
                    "session.updated" -> add(VoiceEvent.Ready)
                    "input_audio_buffer.speech_started" -> add(VoiceEvent.Interrupted)
                    "response.output_audio.delta", "response.audio.delta" -> decode(root.string("delta"))?.let {
                        add(VoiceEvent.Samples(it, root.string("item_id").orEmpty(), root.number("content_index").toInt()))
                    }
                    "response.output_audio_transcript.delta", "response.audio_transcript.delta" ->
                        root.string("delta")?.let { add(VoiceEvent.Transcript(it)) }
                    "response.done" -> {
                        val response = root["response"] as? JsonObject
                        if (response?.string("status") == "failed") unavailable()
                        add(VoiceEvent.TurnEnd((response?.get("usage") as? JsonObject)?.toUsage()))
                    }
                    else -> Unit
                }
            }
        }
    } catch (_: IllegalArgumentException) { unavailable() }
}

/**
 * Exactly one socket per foreground session, never automatically restarted. Audio capture starts only after
 * a positive setup acknowledgement. A bounded inbox and send queue fail closed rather than lag by minutes.
 */
class RealtimeSpeech(private val client: OkHttpClient = defaultClient) {
    companion object {
        private val defaultClient by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS).build() }
    }

    class Link internal constructor(
        private val protocol: RealtimeProtocol, private val socket: WebSocket,
        private val inbox: Channel<String>, private val connection: Settings, private val chat: String
    ) {
        val sampleRate get() = protocol.sampleRate
        private val pending = ArrayDeque<VoiceEvent>()

        fun send(pcm: ByteArray) {
            if (socket.queueSize() > 256_000 || !socket.send(protocol.input(pcm))) unavailable()
        }

        /** With server VAD, the provider cancels synthesis; the client must still drop audio it never played. */
        fun truncate(item: String, part: Int, playedMs: Int) {
            protocol.truncate(item, part, playedMs)?.let { if (!socket.send(it)) unavailable() }
        }

        suspend fun receive(): VoiceEvent {
            while (pending.isEmpty()) pending.addAll(protocol.parse(inbox.receiveCatching().getOrNull() ?: unavailable()))
            val event = pending.removeFirst()
            if (event is VoiceEvent.TurnEnd) {
                recordVoice(connection.id, connection.model, "voice", chat, event.usage)
                RequestBilling.checkMedia(null)
            }
            return event
        }
    }

    suspend fun run(connection: Settings, voice: String, chat: String, session: suspend (Link) -> Unit) {
        val protocol = RealtimeProtocol(connection, voice)
        val request = protocol.request()
        RequestBilling.checkMedia(null)
        val messages = Channel<String>(32)
        val socket = client.voiceClient(connection.proxy).newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!webSocket.send(protocol.setup())) messages.close()
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > 1_048_576 || !messages.trySend(text).isSuccess) {
                    messages.close()
                    webSocket.cancel()
                }
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { messages.close() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { messages.close() }
        })
        try {
            val link = Link(protocol, socket, messages, connection, chat)
            if (withTimeoutOrNull(20_000) { link.receive() } != VoiceEvent.Ready) unavailable()
            session(link)
        } finally {
            // Don't use graceful close: that would transmit previously queued microphone frames after Stop.
            socket.cancel()
            messages.cancel()
        }
    }
}
