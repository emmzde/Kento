package dev.kento.llm

import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okio.BufferedSource

data class ToolCall(
    val id: String, val name: String, val arguments: String,
    /** Opaque content belongs to this exact model and the current tool loop, never a different provider. */
    val native: JsonObject? = null,
    val textMode: Boolean = false
)

data class Turn(
    val role: String, val content: String, val images: List<String> = emptyList(),
    val calls: List<ToolCall> = emptyList(), val callId: String? = null,
    val reasoning: String = "", val files: List<String> = emptyList(), val replay: String = ""
)

data class Reported(
    val input: Long, val output: Long, val cached: Long, val reasoning: Long,
    val charged: Double? = null, val cacheWrite: Long = 0,
    val evalDurationNs: Long = 0, val evalCount: Long = 0
)

data class ModelInfo(
    val id: String, val name: String = "", val context: Int? = null, val output: Int? = null,
    val vision: Boolean? = null, val pdf: Boolean? = null, val tools: Boolean? = null,
    val levels: List<String> = emptyList(), val defaultLevel: String? = null,
    val parameters: Set<String>? = null,
    val priceIn: Double? = null, val priceOut: Double? = null, val priceCached: Double? = null,
    val available: Boolean = true, val sources: Map<String, Evidence> = emptyMap(),
    val modalities: Set<String> = emptySet(), val outputModalities: Set<String> = emptySet(),
    val raw: JsonObject = JsonObject(emptyMap()),
    val pricePerRequest: Double? = null
)

data class GenParams(
    val temperature: Double? = null, val topP: Double? = null, val topK: Int? = null,
    val minP: Double? = null, val output: Int? = null, val frequencyPenalty: Double? = null,
    val presencePenalty: Double? = null, val repetitionPenalty: Double? = null, val seed: Long? = null,
    val effort: String? = null, val context: Int? = null, val supported: Set<String>? = null
)

data class LlmRequest(
    val model: String, val turns: List<Turn>, val tools: JsonArray? = null,
    /** "none", "required", "auto" or a function name. */
    val toolChoice: String? = null, val params: GenParams = GenParams()
)

sealed interface LlmEvent {
    data class Text(val value: String) : LlmEvent
    data class Reasoning(val value: String, val summary: Boolean = false) : LlmEvent
    data class Replay(val value: String) : LlmEvent
    data class Function(val call: ToolCall) : LlmEvent
    data class Accounting(val value: Reported) : LlmEvent
    data class End(val reason: String) : LlmEvent
    data class Observation(val field: String, val value: String) : LlmEvent
}

class ProtocolFailure(val code: String, val detail: String = "", val status: Int? = null) : Exception(code)

data class Credit(val amount: Double, val unit: String, val spent: Double? = null)

/**
 * The network executor owns cancellation and retry policy. This JVM-only layer knows no Android, credentials,
 * databases or translated strings: it can also be used offline to replay a saved exchange.
 */
interface LlmProvider {
    fun models(root: JsonElement): List<ModelInfo>
    fun payload(request: LlmRequest): JsonObject
    fun stream(request: LlmRequest, source: BufferedSource, emit: (LlmEvent) -> Unit)
    fun balance(root: JsonElement): Credit?
    fun check(baseUrl: String): HttpUrl
}

class Adapter(val provider: String, profile: Compatibility = Compatibility()) : LlmProvider {
    val native = provider in setOf("refuseless", "openuncensored", "deepseek", "openrouter", "groq", "mistral",
        "openai", "anthropic", "gemini", "ollama")
    val profile: Compatibility = if (native)
        // A read timeout is connection policy, not a wire-format override.
        Compatibility(extra = profile.extra, headers = profile.headers, timeoutSeconds = profile.timeoutSeconds).validate()
    else profile.validate()
    val protocol: String = when {
        this.profile.protocol != "auto" -> this.profile.protocol
        provider == "openai" -> "responses"
        provider in setOf("anthropic", "gemini", "ollama") -> provider
        else -> "chat"
    }

    override fun models(root: JsonElement) = catalogue(provider, protocol, root)
    override fun check(baseUrl: String) = endpoint(baseUrl, profile.modelsPath.ifBlank {
        if (protocol == "ollama") "api/tags" else "models"
    })
    fun target(baseUrl: String, model: String): HttpUrl {
        val path = profile.chatPath.ifBlank {
            when (protocol) {
                "responses" -> "responses"
                "anthropic" -> "messages"
                "gemini" -> if (profile.stream) "models/{model}:streamGenerateContent" else "models/{model}:generateContent"
                "ollama" -> "api/chat"
                else -> "chat/completions"
            }
        }
        val root = if (profile.engine == "newapi" && protocol == "gemini" && profile.chatPath.isBlank() &&
            baseUrl.trimEnd('/').endsWith("/v1")) baseUrl.trimEnd('/').removeSuffix("/v1") + "/v1beta" else baseUrl
        val url = endpoint(root, path, model.removePrefix("models/"))
        return if (protocol == "gemini" && profile.stream)
            url.newBuilder().addQueryParameter("alt", "sse").build() else url
    }

    override fun balance(root: JsonElement) = readCredit(provider, profile, root)
    override fun payload(request: LlmRequest): JsonObject {
        val source = prepare(request, profile)
        val raw = when (protocol) {
            "responses" -> responses(source, profile)
            "anthropic" -> anthropic(source, profile)
            "gemini" -> gemini(source, profile)
            "ollama" -> ollama(source, profile)
            else -> completions(provider, source, profile)
        }
        if (profile.extra.isEmpty() && profile.omit.isEmpty() && profile.rename.isEmpty()) return raw
        return buildJsonObject {
            for ((name, value) in raw) if (name !in profile.omit) put(profile.rename[name] ?: name, value)
            profile.extra.forEach { (key, value) -> if (key !in profile.omit) put(key, value) }
        }
    }
    override fun stream(request: LlmRequest, source: BufferedSource, emit: (LlmEvent) -> Unit) {
        Decoder(this, request, emit).read(source)
    }
}

internal val emptyObject = JsonObject(emptyMap())
internal fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.obj(key: String) = get(key) as? JsonObject
internal fun JsonObject.items(key: String) = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
internal fun JsonObject.strings(key: String) = (get(key) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
internal fun JsonObject.bool(key: String) = str(key)?.toBooleanStrictOrNull()
internal fun JsonObject.num(key: String) = str(key)?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
internal fun JsonObject.count(key: String) = str(key)?.toLongOrNull()?.takeIf { it >= 0 }
internal fun JsonObject.sizeOf(key: String) = str(key)?.toIntOrNull()?.takeIf { it > 0 }
internal fun JsonObject.at(path: String?): String? {
    if (path.isNullOrBlank()) return null
    var v: JsonElement = this
    for (part in path.split('.')) v = (v as? JsonObject)?.get(part) ?: return null
    return (v as? JsonPrimitive)?.contentOrNull
}
internal fun parseObject(text: String) = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
internal fun ToolCall.args() = parseObject(arguments) ?: emptyObject
internal fun LlmRequest.declarations() = tools?.mapNotNull { (it as? JsonObject)?.obj("function") }.orEmpty()
internal fun LlmRequest.hasTools() = tools?.isNotEmpty() == true
internal fun LlmRequest.system() = turns.filter { it.role == "system" }.joinToString("\n\n") { it.content }
internal fun LlmRequest.conversation() = turns.filterNot { it.role == "system" }
internal fun LlmRequest.functionName(id: String?) =
    turns.asReversed().firstNotNullOfOrNull { t -> t.calls.firstOrNull { it.id == id }?.name }
internal fun String.dataBytes() = substringAfter("base64,", this)
internal fun String.mime() = substringAfter("data:", "").substringBefore(';').ifBlank { "image/jpeg" }
internal fun GenParams.supports(field: String) = supported == null || field in supported
internal fun GenParams.value(level: String? = effort) = (when (level) {
    "minimal", "low" -> 1024
    "medium" -> 4096
    "high" -> 8192
    "xhigh" -> 16384
    "max" -> 32768
    else -> 0
}).coerceAtMost(((output ?: 32769) - 1).coerceAtLeast(0))

/** Replay is data, never a replacement for the current user's instruction or a new tool call. */
internal fun Turn.blocks(protocol: String, model: String): List<JsonObject> {
    if (role != "assistant") return emptyList()
    val opaque = calls.firstOrNull()?.native ?: parseObject(replay) ?: return emptyList()
    if (opaque.str("protocol") != protocol || opaque.str("model") != model) return emptyList()
    return opaque.items("blocks")
}
