package dev.kento.llm

import kotlinx.serialization.json.*

/**
 * Passive metadata only. Endpoints and credentials are never accepted from model data. Server-supplied
 * billing expressions are not executable here; unknown or custom tariffs remain unpriced.
 */
fun declaredEngine(data: JsonElement): String? {
    val root = data as? JsonObject ?: return null
    val name = root.str("engine") ?: root.str("provider") ?: root.str("system_name") ?: return null
    return when (name.lowercase().replace("-", "").replace(" ", "").replace("_", "")) {
        "newapi" -> "newapi"
        "oneapi" -> "oneapi"
        "litellm", "litellmproxy" -> "litellm"
        else -> null
    }
}

/** A documented model row can advertise a route. Only an allowlisted protocol, never a URL, is used. */
fun declaredModelProtocol(row: JsonObject): String? {
    val methods = row.strings("supportedGenerationMethods")
    if (methods != null && "generateContent" in methods && row.str("name")?.startsWith("models/") == true)
        return "gemini"
    return declaredProtocol(row)
}

/** Normalize only explicit API URLs entered by the owner, without sending any discovery requests. */
fun protocolForAddress(address: String): String? = when {
    address.trimEnd('/').endsWith("/api/tags") || address.trimEnd('/').endsWith("/api/chat") -> "ollama"
    address.trimEnd('/').endsWith("/responses") -> "responses"
    address.trimEnd('/').endsWith("/messages") -> "anthropic"
    address.trimEnd('/').endsWith("/v1beta") -> "gemini"
    else -> null
}

/** Public, host-relative pricing metadata is optional and may cover models the key cannot use. */
fun withGatewayPricing(models: List<ModelInfo>, root: JsonElement, p: Compatibility): List<ModelInfo> {
    val data = root as? JsonObject ?: return models
    val entries = data.items("data").associateBy { it.str("model_name") }
    val ratio = data.obj("group_ratio")?.num(p.group)
    val now = System.currentTimeMillis()
    return models.map { model ->
        val row = entries[model.id] ?: return@map model
        // Only join an allowlist of declared capabilities. No model may replace its ID or the server path.
        val extra = row.filterKeys { it in setOf("supported_endpoint", "supported_endpoint_types", "supported_endpoints") }
        val updated = model.copy(raw = JsonObject(extra + model.raw))
        val permitted = row.strings("enable_groups")
        if (p.group.isBlank() || permitted != null && p.group !in permitted || ratio == null ||
            !p.currency.equals("USD", true) || !row.str("billing_expr").isNullOrBlank() ||
            model.priceIn != null || model.priceOut != null || model.pricePerRequest != null) return@map updated
        if (row.count("quota_type") == 1L) {
            val fee = row.num("model_price")?.times(ratio)?.takeIf(Double::isFinite) ?: return@map updated
            return@map updated.copy(priceIn = 0.0, priceOut = 0.0, priceCached = 0.0, pricePerRequest = fee,
                sources = model.sources + ("pricePerRequest" to Evidence("gateway", now)))
        }
        if (p.quotaPerUnit == null || row.count("quota_type") != 0L) return@map updated
        val rate = row.num("model_ratio") ?: return@map updated
        val completion = row.num("completion_ratio") ?: return@map updated
        val tokenRate = GatewayPrice(rate, completion, ratio, p.currency)
        val input = tokenRate.cost(1_000_000, 0) / p.quotaPerUnit
        val output = tokenRate.cost(0, 1_000_000) / p.quotaPerUnit
        val cached = input * (row.num("cache_ratio") ?: 1.0)
        if (!input.isFinite() || !output.isFinite() || !cached.isFinite()) return@map updated
        val evidence = listOf("priceIn", "priceOut", "priceCached").associateWith { Evidence("gateway", now) }
        updated.copy(priceIn = input, priceOut = output, priceCached = cached, sources = model.sources + evidence)
    }
}

/** One API calls its configurable unit "_usd" even on sites configured for non-USD display. */
fun dashboardBalance(subscription: JsonElement, usage: JsonElement, p: Compatibility): Credit? {
    val limit = (subscription as? JsonObject)?.num("hard_limit_usd") ?: return null
    val spent = (usage as? JsonObject)?.num("total_usage")?.div(100.0) ?: return null
    return Credit(limit - spent, p.currency.ifBlank { "credits" }, spent)
}
