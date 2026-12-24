package dev.kento.data.settings

/** Suggestions only. Lower confidence matches never supply a rate, context limit or device permission. */
internal object ModelIdentity {
    enum class Confidence { EXACT, CANONICAL, NORMALIZED, FAMILY }
    data class Hint(val id: String, val confidence: Confidence)

    private val revisions = Regex("""(?:[-_.](?:20\d{2}[-_.]?[01]\d[-_.]?[0-3]\d)|:free|-instruct)+$""")
    private val families = listOf("deepseek", "gpt-oss", "qwen", "glm", "kimi", "minimax", "doubao", "llama",
        "gemma", "gemini", "mistral", "mixtral", "claude", "gpt")
    private fun base(id: String) = id.substringAfterLast('/').lowercase().replace(revisions, "")
    fun find(provider: String, raw: String, ids: Set<String>): Hint? {
        val id = raw.trim().lowercase().removePrefix("models/")
        if (id.isEmpty() || id.length > 1024) return null
        val exact = "$provider/$id"
        if (exact in ids) return Hint(exact, Confidence.EXACT)
        if (id in ids) return Hint(id, Confidence.CANONICAL)
        val short = base(id)
        if (short.isEmpty()) return null
        // A name shared by several providers must not be arbitrarily attributed to one of them.
        val direct = ids.asSequence().filter { it.substringAfterLast('/') == id }.singleOrNull()
        if (direct != null) return Hint(direct, Confidence.CANONICAL)
        val candidates = ids.asSequence().filter { base(it) == short }.toList()
        val match = candidates.singleOrNull { it.startsWith("$provider/") } ?: candidates.singleOrNull()
        if (match != null) return Hint(match, Confidence.NORMALIZED)
        val family = families.firstOrNull {
            short.startsWith(it) && short.getOrNull(it.length)?.isLetter() != true
        } ?: return null
        return Hint(family, Confidence.FAMILY)
    }
}
