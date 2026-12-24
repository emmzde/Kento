package dev.kento.llm

import kotlinx.serialization.json.*

/** Same parser for native catalogues and compatible model lists; never invent a strength from a missing flag. */
internal fun catalogue(provider: String, protocol: String, root: JsonElement): List<ModelInfo> {
    val obj = root as? JsonObject
    val rows = (obj?.get("data") as? JsonArray)
        ?: (if (provider != "refuseless") ((obj?.get("models") as? JsonArray) ?: (root as? JsonArray)) else null)
        ?: throw ProtocolFailure("catalog")
    return rows.mapNotNull { entry ->
        val row = entry as? JsonObject ?: (entry as? JsonPrimitive)?.let { buildJsonObject { put("id", it) } }
            ?: return@mapNotNull null
        val id = (row.str("id") ?: row.str("model") ?: row.str("model_name") ?: row.str("name"))?.takeIf { it.isNotBlank() }
            ?.let { if (protocol == "gemini") it.removePrefix("models/") else it } ?: return@mapNotNull null
        val price = row.obj("pricing")
        val caps = row.obj("capabilities")
        val arch = row.obj("architecture")
        val supported = row.strings("supported_parameters")?.toSet()
        val effort = row.obj("effort")
        val reasoning = row.obj("reasoning")
        val input = (row.strings("input_modalities") ?: arch?.strings("input_modalities"))?.toSet()
        val output = (row.strings("output_modalities") ?: arch?.strings("output_modalities"))?.toSet()
        val context = listOf("context_length", "context_window", "max_context_length", "max_model_len",
            "max_input_tokens", "inputTokenLimit", "max_input_length").firstNotNullOfOrNull(row::sizeOf)
        val cap = row.sizeOf("max_output_tokens") ?: row.sizeOf("max_completion_tokens") ?:
            row.sizeOf("outputTokenLimit") ?: row.obj("top_provider")?.sizeOf("max_completion_tokens")
        val visual = row.bool("vision") ?: caps?.bool("vision") ?: input?.contains("image")
        val features = row.bool("tools") ?: caps?.bool("function_calling") ?: row.bool("supports_function_calling")
            ?: supported?.contains("tools")
        val pdf = row.bool("supports_pdf_input") ?: input?.let { "pdf" in it || provider == "openrouter" && "file" in it }
        val declared = row.strings("reasoning_efforts") ?: effort?.strings("supported_levels")
            ?: row.obj("thinking")?.strings("values") ?: reasoning?.strings("supported_efforts")
            ?: if (provider == "openrouter" && reasoning?.get("supported_efforts") is JsonNull)
                listOf("none", "minimal", "low", "medium", "high", "xhigh", "max") else null
        val levels = (declared ?: documentedLevels(provider, id))
            .filter { it.isNotBlank() && (reasoning?.bool("mandatory") != true || it !in listOf("off", "none")) }
            .distinct()
        val zero = protocol == "ollama"
        val usd = price?.str("currency")?.equals("USD", true) != false
        fun rate(perM: String, perToken: String): Double? = when {
            zero -> 0.0
            !usd || price == null -> null
            else -> price.num(perM) ?: price.num(perToken)?.times(1_000_000.0)?.takeIf { it.isFinite() }
        }
        val priceIn = rate("input_per_m", "prompt")
        val priceOut = rate("output_per_m", "completion")
        val priceCached = rate("cached_input_per_m", "input_cache_read") ?: priceIn
        val fixed = if (usd && !zero) price?.num("request") ?: price?.num("per_request") else null
        val now = System.currentTimeMillis()
        val source = buildMap {
            for ((key, value) in mapOf("context" to context, "output" to cap, "tools" to features, "vision" to visual,
                "pdf" to pdf, "reasoning" to levels.takeIf { it.isNotEmpty() }, "parameters" to supported,
                "priceIn" to priceIn, "priceOut" to priceOut, "priceCached" to priceCached, "pricePerRequest" to fixed)) {
                val builtIn = zero && key.startsWith("price") || key == "reasoning" && declared == null
                if (value != null) put(key, Evidence(if (builtIn) "adapter" else "catalog", now))
            }
        }
        ModelInfo(id, row.str("displayName") ?: row.str("display_name") ?: row.str("name").orEmpty(), context, cap,
            visual, pdf, features, levels, row.str("reasoning_default") ?: effort?.str("default_level")
                ?: effort?.str("default") ?: reasoning?.str("default_effort"), supported, priceIn, priceOut, priceCached,
            available = row.bool("available") != false && row.bool("active") != false,
            sources = source, modalities = input.orEmpty(), outputModalities = output.orEmpty(), raw = row, pricePerRequest = fixed)
    }.distinctBy { it.id }
}

/** /api/show may be expensive for a large local collection; fetch it only for a selected model. */
fun ollamaDetails(id: String, root: JsonObject): ModelInfo {
    val caps = root.strings("capabilities")
    val stats = root.obj("model_info") ?: emptyObject
    val context = stats.keys.firstOrNull { it.endsWith(".context_length") }?.let(stats::sizeOf)
    val values = root.obj("thinking")?.strings("values").orEmpty()
    val booleanSwitch = caps?.contains("thinking") == true && values.all { it in setOf("false", "true") }
    val levels = if (booleanSwitch) listOf("off", "high") else values
    val supported = setOf("temperature", "top_k", "top_p", "min_p", "seed", "repetition_penalty", "max_tokens",
        "frequency_penalty", "presence_penalty") + if (booleanSwitch) setOf("think_boolean") else emptySet()
    return ModelInfo(id, id, context, vision = caps?.contains("vision"), tools = caps?.contains("tools"),
        levels = levels, parameters = supported, priceIn = 0.0, priceOut = 0.0, priceCached = 0.0, raw = root)
}

/** Gateways may publish a preferred protocol in the catalogue. Never guess a route from a model's name alone. */
fun declaredProtocol(row: JsonObject): String? {
    val routes = row.strings("supported_endpoint_types") ?: row.strings("supported_endpoint")
        ?: row.strings("supported_endpoints") ?: return null
    val id = (row.str("id") ?: row.str("model_name")).orEmpty().lowercase()
    return when {
        "claude" in id && routes.any { it in setOf("anthropic", "messages", "anthropic_messages") } -> "anthropic"
        "gemini" in id && routes.any { it in setOf("gemini", "generateContent") } -> "gemini"
        routes.any { it in setOf("responses", "openai-response", "openai-responses") } -> "responses"
        else -> null
    }
}

/** Profile-defined public billing routes may use a non-USD currency. Do not treat arbitrary credits as dollars. */
internal fun readCredit(provider: String, p: Compatibility, root: JsonElement): Credit? {
    val top = root as? JsonObject ?: return null
    val data = top.obj("data") ?: top
    if (provider == "deepseek") {
        val info = top.items("balance_infos").firstOrNull { it.num("total_balance") != null } ?: return null
        return Credit(info.num("total_balance")!!, info.str("currency")?.uppercase() ?: return null)
    }
    if (provider == "openrouter") {
        data.num("limit_remaining")?.let { return Credit(it, "USD", data.num("usage")) }
        val total = data.num("total_credits") ?: return null
        val used = data.num("total_usage") ?: return null
        return Credit(total - used, "USD", used)
    }
    if (p.engine == "litellm" || p.balancePath.trim('/') == "key/info") {
        val info = data.obj("info") ?: data
        val limit = info.num("max_budget") ?: return null
        val spent = info.num("spend") ?: return null
        return Credit(limit - spent, p.currency.ifBlank { "USD" }, spent)
    }
    if (data.bool("unlimited_quota") == true) return null
    if (data.num("total_available") != null) {
        val remaining = data.num("total_available") ?: return null
        val used = data.num("total_used")
        if (p.quotaPerUnit == null || p.currency.isEmpty()) return Credit(remaining, "quota", used)
        return Credit(remaining / p.quotaPerUnit, p.currency, used?.div(p.quotaPerUnit))
    }
    val unit = data.str("unit") ?: data.str("currency") ?: p.currency.ifBlank {
        if (provider in setOf("refuseless", "openuncensored")) "USD" else "credits"
    }
    data.num("remaining_usd")?.let { return Credit(it, "USD") }
    data.num("remaining_quota")?.let { return Credit(it, unit, data.num("used_quota")) }
    data.num("limit_remaining")?.let { return Credit(it, unit, data.num("usage")) }
    val value = data.num("available") ?: data.num("balance") ?: data.num("remaining") ?: return null
    return Credit(value, unit.uppercase(), data.num("key_spent"))
}

/** An explicit exchange unit is required, even if a gateway convention usually implies a fixed ratio. */
data class GatewayPrice(val modelRatio: Double, val completionRatio: Double, val groupRatio: Double, val unit: String) {
    init {
        require(listOf(modelRatio, completionRatio, groupRatio).all { it >= 0 && it.isFinite() } && unit.isNotBlank())
    }

    fun cost(input: Long, output: Long): Double {
        require(input >= 0 && output >= 0)
        return groupRatio * modelRatio * (input + output * completionRatio)
    }
}

/** Only explicit modalities, API methods and unambiguous task IDs hide a model from the chat picker. */
fun ModelInfo.kind(): String {
    val declared = (raw.str("task") ?: raw.str("model_type") ?: raw.str("type")).orEmpty().lowercase()
    when (declared) {
        "chat", "chat_completion", "text-generation", "text_generation" -> return "chat"
        "embedding", "embeddings", "text-embedding" -> return "embedding"
        "rerank", "reranking" -> return "rerank"
        "tts", "stt", "transcription", "audio", "text-to-speech", "speech-to-text" -> return "voice"
        "image", "image_generation", "text-to-image" -> return "image"
        "video", "video_generation" -> return "video"
    }
    val methods = raw.strings("supportedGenerationMethods").orEmpty()
    if ("embedContent" in methods && "generateContent" !in methods) return "embedding"
    if ("text" !in outputModalities) {
        if ("image" in outputModalities) return "image"
        if ("audio" in outputModalities) return "voice"
        if ("video" in outputModalities) return "video"
    }
    return taskFromId(id).ifEmpty { if ("text" in outputModalities || "generateContent" in methods) "chat" else "" }
}

private val taskId = Regex("""(?:^|[_.:-])(rerank(?:er|ing)?|embed(?:ding|dings)?|tts|whisper|transcribe|speech)(?:[_.:-]|$)""")
fun taskFromId(id: String): String {
    val name = id.substringAfterLast('/').lowercase()
    val token = taskId.find(name)?.groupValues?.get(1).orEmpty()
    return when {
        token.startsWith("rerank") -> "rerank"
        token.startsWith("embed") -> "embedding"
        token.isNotEmpty() -> "voice"
        listOf("gpt-image-", "dall-e-", "stable-diffusion-", "flux.1-", "imagen-").any(name::startsWith) -> "image"
        listOf("sora-", "veo-").any(name::startsWith) -> "video"
        else -> ""
    }
}
