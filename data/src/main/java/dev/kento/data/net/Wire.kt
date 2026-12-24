package dev.kento.data.net

import dev.kento.core.text.tr
import dev.kento.data.settings.*
import dev.kento.llm.Adapter
import dev.kento.llm.GenParams
import dev.kento.llm.LlmRequest
import dev.kento.llm.ModelInfo
import dev.kento.llm.kind
import dev.kento.llm.taskFromId
import kotlinx.serialization.json.*
import java.io.IOException

typealias ToolCall = dev.kento.llm.ToolCall
typealias Turn = dev.kento.llm.Turn

/** Retain source compatibility at callers while the JVM layer works in events. */
data class Delta(
    val text: String, val thinking: Boolean = false, val tool: ToolCall? = null,
    val usage: Reported? = null, val replay: String = ""
)

open class ProviderIssue(
    message: String, val status: Int? = null, val retryAfterMs: Long? = null,
    val code: String? = null, internal val correction: String? = null
) : IOException(message)
class StreamCut : ProviderIssue(tr("Соединение прервалось до конца ответа"))
const val TOOL_CHOICE_NONE = "none"
internal val wireJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
internal fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.strings(key: String) = (get(key) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

internal fun ModelInfo.option(provider: String): ModelOption {
    val pricing = raw["pricing"] as? JsonObject
    fun JsonObject.rate(key: String) = str(key)?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
    fun JsonObject.perMillion(key: String) = rate(key)?.times(1_000_000)?.takeIf(Double::isFinite)
    val long = (pricing?.get("long_context") as? JsonObject)?.let { l ->
        val threshold = l.str("threshold")?.toLongOrNull() ?: return@let null
        val input = l.rate("input_per_m") ?: return@let null
        LongContext(threshold, input, l.rate("cached_input_per_m") ?: input, l.rate("output_per_m") ?: return@let null,
            l.rate("cache_write_per_m"))
    } ?: if (provider == "openrouter") {
        (pricing?.get("overrides") as? JsonArray)?.filterIsInstance<JsonObject>()?.mapNotNull { tier ->
            val threshold = tier.str("min_prompt_tokens")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val input = tier.perMillion("prompt") ?: priceIn ?: return@mapNotNull null
            val output = tier.perMillion("completion") ?: priceOut ?: return@mapNotNull null
            // min_prompt_tokens is inclusive; LongContext stores the last normal-size prompt.
            LongContext(threshold - 1, input, tier.perMillion("input_cache_read") ?: priceCached ?: input, output,
                tier.perMillion("input_cache_write"))
        }?.minByOrNull(LongContext::threshold)
    } else null
    val mapped = levels.map { if (it == "none") "off" else it }.distinct()
    val efforts = if (provider == "refuseless") mapped.filter { it in EFFORT_ORDER }.sortedBy(EFFORT_ORDER::indexOf) else mapped
    val declaredChoice = raw.str("supports_forced_tool_choice")?.toBooleanStrictOrNull()
        ?: (raw["capabilities"] as? JsonObject)?.str("forced_tool_choice")?.toBooleanStrictOrNull()
    val choice = declaredChoice ?: knownForcedChoice(provider, id)
    val evidence = sources.mapValues { it.value.source }.toMutableMap()
    if (choice != null) evidence["forcedToolChoice"] =
        if (declaredChoice != null) "catalog" else "Refuseless · 2026-11-24"
    return ModelOption(id, efforts, name, context, vision, raw.str("abliterated")?.toBooleanStrictOrNull() ?: true,
        defaultLevel, priceIn, priceOut, priceCached, pricing?.str("discounted") == "true", long, available, output,
        tools, parameters, pdf, if (sources.isEmpty()) "" else "catalog", evidence,
        pricing?.rate("cache_write_per_m") ?: pricing?.perMillion("input_cache_write"), kind(), choice, pricePerRequest)
}

/** The 0.6 recording applies to one exact account dialect and ID, not to the Gemma family. */
private fun knownForcedChoice(provider: String, model: String): Boolean? =
    false.takeIf { provider == "refuseless" && model == "gemma-4-26b-storyteller" }

fun ModelOption.chatEligible(): Boolean = kind.ifBlank { taskFromId(id) } in setOf("", "chat")

fun Settings.supportsForcedChoice(): Boolean =
    (option()?.forcedToolChoice ?: knownForcedChoice(provider, model)) != false

internal fun canonical(
    s: Settings, messages: List<Turn>, tools: JsonArray? = null, temperature: Double? = null,
    toolChoice: String? = null, maxTokens: Int? = null, chat: Boolean = false, effort: String? = null
): LlmRequest {
    val sampling = if (chat) s.sampling() else Sampling()
    val level = (effort ?: if (chat) s.effort() else s.quietEffort())?.takeIf { it in s.levels() }
    val option = s.option()
    val output = (maxTokens ?: if (chat) s.maxTokens(level) else null)?.let {
        minOf(it, option?.maxOutput?.takeIf { value -> value > 0 } ?: Int.MAX_VALUE)
    }
    val context = option?.contextLength?.coerceAtMost((s.historyTokens.toLong() + (output ?: s.maxTokens())).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    val choice = toolChoice.takeIf { it == null || it in setOf("none", "auto") || s.supportsForcedChoice() }
    return LlmRequest(s.model, messages, tools, choice, GenParams(
        temperature ?: sampling.temperature, sampling.topP, sampling.topK, sampling.minP, output,
        sampling.frequencyPenalty, sampling.presencePenalty, sampling.repetitionPenalty, sampling.seed,
        level, context, option?.supportedParameters))
}

internal fun payload(s: Settings, messages: List<Turn>, tools: JsonArray? = null, temperature: Double? = null,
    toolChoice: String? = null, maxTokens: Int? = null, chat: Boolean = false, effort: String? = null): JsonObject =
    Adapter(s.provider, s.compatibility.forModel(s.model)).payload(
        canonical(s, messages, tools, temperature, toolChoice, maxTokens, chat, effort))

fun Settings.supportsTools(): Boolean = when (compatibility.forModel(model).toolMode) {
    "text" -> true
    "off" -> false
    else -> option()?.tools != false
}
