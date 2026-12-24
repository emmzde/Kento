package dev.kento.data.net

import dev.kento.core.text.tr
import dev.kento.data.settings.ImageEndpoint
import kotlinx.serialization.json.*

private const val IMAGE_RATE_DAY = "2026-12-13"
private const val OPENAI_RATES = "https://developers.openai.com/api/docs/pricing"
private const val GEMINI_RATES = "https://ai.google.dev/gemini-api/docs/pricing"

/** USD per million tokens, standard online tier only. Never apply a native price to a compatible gateway. */
private data class ImageRates(val textIn: Double, val imageIn: Double, val imageOut: Double,
    val textOut: Double, val source: String, val oneK: String? = null)

private fun ImageEndpoint.rates(model: String): ImageRates? {
    val service = baseUrl.trimEnd('/')
    return when {
        provider == "openai" && service == "https://api.openai.com/v1" -> when (model) {
            "gpt-image-2.6-sunburst", "gpt-image-2.6-flare" -> ImageRates(5.0, 8.0, 30.0, 0.0, OPENAI_RATES)
            else -> null
        }
        provider == "gemini" && service in setOf("https://generativelanguage.googleapis.com/v1beta",
            "https://generativelanguage.googleapis.com/v1") -> when (model) {
            "gemini-2.5-flash-image" -> ImageRates(.30, .30, 30.0, 2.50, GEMINI_RATES, "$0.039")
            "gemini-3.1-flash-image", "gemini-3.1-flash-image-preview" ->
                ImageRates(.50, .50, 60.0, 3.0, GEMINI_RATES, "$0.067")
            "gemini-3-pro-image", "gemini-3-pro-image-preview" ->
                ImageRates(2.0, 2.0, 120.0, 12.0, GEMINI_RATES, "$0.134")
            else -> null
        }
        else -> null
    }
}

fun ImageEndpoint.imageRateSource(model: String): String =
    rates(model)?.let { it.source + " · " + IMAGE_RATE_DAY } ?: "catalog"

fun ImageEndpoint.imageQuote(model: ImageModel, references: Int): String? {
    model.priceText(references)?.let { return "≈$it" }
    val rate = rates(model.id) ?: return if (provider == "openrouter") tr("Цена в ответе провайдера") else null
    return if (rate.oneK != null) tr("≈{0} за вывод 1K + запрос · тариф {1}", rate.oneK, IMAGE_RATE_DAY)
        else tr("По размеру и качеству · тариф {0}", IMAGE_RATE_DAY)
}

private fun JsonObject?.count(name: String) = (this?.get(name) as? JsonPrimitive)?.longOrNull?.takeIf { it in 0..1_000_000_000 }

internal fun imageUsage(
    endpoint: ImageEndpoint, model: ImageModel, references: Int, usage: JsonObject?, metadata: JsonObject?, ouCharge: Double?
): Usage {
    val rate = endpoint.rates(model.id)
    val charge = when (endpoint.provider) {
        "openuncensored" -> ouCharge
        "openrouter" -> (usage?.get("cost") as? JsonPrimitive)?.doubleOrNull
        else -> null
    }?.takeIf { it.isFinite() && it >= 0.0 }
    var input = usage.count("input_tokens") ?: usage.count("prompt_tokens")
    var output = usage.count("output_tokens") ?: usage.count("completion_tokens")
    var thinking = 0L
    var estimate = model.priceUsd?.let { it + (model.priceInputUsd ?: 0.0) * references }
    if (endpoint.provider == "gemini") {
        input = metadata.count("promptTokenCount")
        val candidates = metadata.count("candidatesTokenCount")
        thinking = metadata.count("thoughtsTokenCount") ?: 0L
        output = candidates?.plus(thinking)
        val parts = (metadata?.get("candidatesTokensDetails") as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
        val images = parts.filter { it.str("modality") == "IMAGE" }.sumOf { it.count("tokenCount") ?: 0L }
        if (rate != null && input != null && candidates != null && images in 1..candidates &&
            metadata.count("cachedContentTokenCount").let { it == null || it == 0L }) {
            estimate = (input * rate.textIn + images * rate.imageOut +
                (candidates - images + thinking) * rate.textOut) / 1_000_000
        }
    } else if (endpoint.provider == "openai") {
        val details = usage?.get("input_tokens_details") as? JsonObject
        val images = details.count("image_tokens")
        val text = details.count("text_tokens")
        if (rate != null && input != null && output != null && output > 0 &&
            images != null && text != null && images + text == input &&
            details.count("cached_tokens").let { it == null || it == 0L }) {
            estimate = (text * rate.textIn + images * rate.imageIn + output * rate.imageOut) / 1_000_000
        }
    }
    val priced = estimate?.takeIf { charge == null && it.isFinite() && it >= 0.0 }
    return Usage(input = input ?: 0L, output = output ?: 0L, reasoning = thinking,
        charged = charge ?: 0.0, estimated = priced ?: 0.0, requests = 1,
        exact = if (charge != null) 1 else 0, unpriced = if (charge == null && priced == null) 1 else 0)
}
