package dev.kento.data.net

import dev.kento.core.text.tr

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** A listing in an image-provider catalogue. Unknown pricing stays unknown, never zero. */
@Serializable
data class ImageModel(
    val id: String,
    val name: String = id,
    val generate: Boolean = true,
    val edit: Boolean = false,
    val maxInputs: Int? = null,
    val priceUsd: Double? = null,
    /** Reference editors bill each input picture on top of the base price. */
    val priceInputUsd: Double? = null,
    val description: String = "",
    val minInputs: Int = 1
) {
    fun accepts(references: Int) = if (references == 0) generate else edit && references >= minInputs.coerceAtLeast(1) &&
        (maxInputs == null || references <= maxInputs)

    /** "$0.0255 + $0.0102 за фото · всего $0.0459" for this request, or the base price alone. */
    fun priceText(references: Int): String? {
        fun usd(v: Double) = "$" + java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
        val base = priceUsd?.takeIf { it.isFinite() && it >= 0 } ?: return null
        val extra = priceInputUsd?.takeIf { it.isFinite() && it >= 0 } ?: return tr("{0} за изображение", usd(base))
        val total = java.math.BigDecimal.valueOf(base).add(java.math.BigDecimal.valueOf(extra).multiply(references.toBigDecimal())).toDouble()
        return if (references > 0) tr("{0} + {1} за фото · всего {2}", usd(base), usd(extra), usd(total))
            else tr("{0} + {1} за каждое фото", usd(base), usd(extra))
    }
}

internal fun imageCatalog(raw: String): List<ImageModel> {
    val root = wireJson.parseToJsonElement(raw)
    val items = (root as? JsonObject)?.get("data") as? JsonArray ?: root as? JsonArray
        ?: throw ProviderIssue(tr("Неверный формат каталога изображений"))
    return items.mapNotNull { item ->
        val m = item as? JsonObject ?: return@mapNotNull null
        val id = m.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val ops = m.strings("operations")
        ImageModel(id, m.str("name") ?: id, ops?.contains("generate") ?: true, ops?.contains("edit") ?: false,
            m.str("max_input_images")?.toIntOrNull(), m.str("price_per_image_usd")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 },
            priceInputUsd = m.str("price_per_input_image_usd")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 },
            description = m.str("description").orEmpty().take(200), minInputs = m.str("min_input_images")?.toIntOrNull() ?: 1)
    }.distinctBy { it.id }
}

/** Only the published image-capable subset, not every chat model on the account. */
internal fun imageCatalog(provider: String, raw: String): List<ImageModel> {
    if (provider == "openuncensored") return imageCatalog(raw)
    val root = wireJson.parseToJsonElement(raw) as? JsonObject
    val entries = root?.get(if (provider == "gemini") "models" else "data") as? JsonArray
        ?: throw ProviderIssue(tr("Неверный формат каталога изображений"))
    return entries.mapNotNull { entry ->
        val obj = entry as? JsonObject ?: return@mapNotNull null
        when (provider) {
            "openai" -> {
                val id = obj.str("id") ?: return@mapNotNull null
                if (!id.startsWith("gpt-image-") && id != "chatgpt-image-latest") return@mapNotNull null
                ImageModel(id, edit = true, maxInputs = 16)
            }
            "gemini" -> {
                val id = obj.str("name")?.removePrefix("models/") ?: return@mapNotNull null
                if (!id.startsWith("gemini-") || ("-image" !in id && "nano-banana" !in id) ||
                    obj.strings("supportedGenerationMethods")?.contains("generateContent") == false) return@mapNotNull null
                ImageModel(id, name = obj.str("displayName") ?: id, edit = true,
                    maxInputs = if (id.startsWith("gemini-2.5-")) 3 else 14,
                    description = obj.str("description").orEmpty().take(200))
            }
            "openrouter" -> {
                val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val architecture = obj["architecture"] as? JsonObject
                val supported = obj["supported_parameters"] as? JsonObject
                val typed = (obj["input_modalities"] as? JsonArray)?.filterIsInstance<JsonObject>()
                    ?.firstOrNull { it.str("type") == "image" }?.get("supported_inputs") as? JsonObject
                val range = (typed?.get("references") ?: supported?.get("input_references")) as? JsonObject
                val limit = range?.str("max")?.toIntOrNull()?.coerceIn(0, 16)
                val minimum = range?.str("min")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val refs = (limit ?: 0) > 0 || (limit == null && architecture?.strings("input_modalities")?.contains("image") == true)
                ImageModel(id, obj.str("name") ?: id, generate = minimum == 0, edit = refs,
                    maxInputs = limit ?: if (refs) 16 else 0, description = obj.str("description").orEmpty().take(200),
                    minInputs = minimum.coerceAtLeast(1))
            }
            else -> null
        }
    }.distinctBy { it.id }
}
