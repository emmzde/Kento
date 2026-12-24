package dev.kento.llm

private val basic = listOf("low", "medium", "high")
private val extended = basic + "xhigh" + "max"
private val optionalBudget = listOf("off") + basic
private val dated = Regex("""-(?:20\d\d-\d\d-\d\d|20\d{6})$""")

/**
 * Native /models often returns only IDs. These exact documents were checked on 2026-12-13; do not apply
 * their controls to third-party aliases or new, unverified model generations. Catalogue data wins.
 */
internal fun documentedLevels(provider: String, id: String): List<String> {
    val model = id.lowercase().replace(dated, "")
    return when (provider) {
        "openai" -> when (model) {
            "gpt-6.3-astra", "gpt-6.2-astra", "gpt-6.2-sol" -> extended
            "gpt-6.1-terra", "gpt-6-luna" -> listOf("off") + extended
            "gpt-5.5", "gpt-5.4", "gpt-5.2" -> optionalBudget + "xhigh"
            "gpt-5.1" -> optionalBudget
            "gpt-5" -> listOf("minimal") + basic
            else -> emptyList()
        }
        "anthropic" -> when (model) {
            "claude-fable-5-2", "claude-fable-5-1", "claude-fable-5",
            "claude-mythos-5-2", "claude-mythos-5-1", "claude-mythos-5",
            "claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5",
            "claude-opus-5", "claude-sonnet-5" -> extended
            "claude-opus-4-8", "claude-opus-4-7" -> listOf("off") + extended
            "claude-opus-4-6", "claude-sonnet-4-6" -> optionalBudget + "max"
            "claude-opus-4-5", "claude-sonnet-4-5", "claude-haiku-4-5" -> optionalBudget
            else -> emptyList()
        }
        "gemini" -> when (model) {
            "gemini-4-argon", "gemini-3.8-flash", "gemini-3.1-pro-preview", "gemini-2.5-pro" -> basic
            "gemini-3.6-flash", "gemini-3.5-flash-lite", "gemini-3-flash-preview" -> listOf("minimal") + basic
            "gemini-3-pro-preview" -> listOf("low", "high")
            "gemini-2.5-flash", "gemini-2.5-flash-lite" -> optionalBudget
            else -> emptyList()
        }
        "groq" -> when (model) {
            "openai/gpt-oss-120b", "openai/gpt-oss-20b" -> basic
            "qwen/qwen3.8-27b" -> optionalBudget
            else -> emptyList()
        }
        else -> emptyList()
    }
}
