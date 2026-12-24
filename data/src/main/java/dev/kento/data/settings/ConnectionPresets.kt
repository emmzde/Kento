package dev.kento.data.settings

import dev.kento.llm.Compatibility
import java.util.UUID

/** Curated origins, never replaced from downloaded model metadata. A regional account keeps its own key. */
data class ConnectionPreset(
    val id: String, val name: String, val base: String, val website: String,
    val compatibility: Compatibility = Compatibility(), val local: Boolean = false,
    val native: Boolean = false, val reviewed: String = "2026-12-13"
) {
    fun create(accountId: String = UUID.randomUUID().toString()) =
        Settings(id = accountId, provider = id, name = name, baseUrl = base, compatibility = compatibility)
}

object ConnectionPresets {
    val popular = listOf(
        ConnectionPreset("refuseless", "Refuseless", REFUSELESS_URL, "https://refuseless.com", native = true),
        ConnectionPreset("openuncensored", "OpenUncensored", OPENUNCENSORED_URL, "https://openuncensored.com", native = true),
        ConnectionPreset("openai", "OpenAI", "https://api.openai.com/v1", "https://platform.openai.com/api-keys", native = true),
        ConnectionPreset("anthropic", "Anthropic", "https://api.anthropic.com/v1", "https://console.anthropic.com/settings/keys", native = true),
        ConnectionPreset("gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta", "https://aistudio.google.com/apikey", native = true),
        ConnectionPreset("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "https://platform.deepseek.com/api_keys", native = true),
        ConnectionPreset("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "https://openrouter.ai/settings/keys", native = true),
        ConnectionPreset("groq", "Groq", "https://api.groq.com/openai/v1", "https://console.groq.com/keys", native = true),
        ConnectionPreset("mistral", "Mistral", "https://api.mistral.ai/v1", "https://console.mistral.ai/api-keys", native = true),
        ConnectionPreset("ollama", "Ollama", "http://127.0.0.1:11434", "https://docs.ollama.com", local = true, native = true)
    )
    private val minimax = Compatibility(protocol = "anthropic", authHeader = "Authorization", authPrefix = "Bearer ",
        reasoning = "thinking", omit = setOf("temperature", "top_p"))
    private val qwen = Compatibility(protocol = "chat", reasoning = "enable_thinking", replay = "tools")
    private val glm = Compatibility(protocol = "chat", reasoning = "thinking", replay = "tools")
    val others = listOf(
        ConnectionPreset("alibaba", "Qwen · Singapore", "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
            "https://modelstudio.console.alibabacloud.com", qwen),
        ConnectionPreset("alibaba-cn", "Qwen · Beijing", "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "https://bailian.console.aliyun.com", qwen),
        ConnectionPreset("minimax", "MiniMax · Global", "https://api.minimax.io/anthropic/v1", "https://platform.minimax.io", minimax),
        ConnectionPreset("minimax-cn", "MiniMax · China", "https://api.minimax.cn/anthropic/v1", "https://platform.minimax.cn", minimax),
        ConnectionPreset("moonshotai", "Kimi · Global", "https://api.moonshot.ai/v1", "https://platform.moonshot.ai",
            Compatibility(protocol = "chat", reasoning = "thinking", replay = "tools")),
        ConnectionPreset("moonshotai-cn", "Kimi · China", "https://api.moonshot.cn/v1", "https://platform.moonshot.cn",
            Compatibility(protocol = "chat", reasoning = "thinking", replay = "tools")),
        ConnectionPreset("zai", "Z.ai · GLM", "https://api.z.ai/api/paas/v4", "https://z.ai/manage-apikey/apikey-list", glm),
        ConnectionPreset("zhipuai", "Zhipu · China", "https://open.bigmodel.cn/api/paas/v4", "https://open.bigmodel.cn", glm),
        ConnectionPreset("siliconflow", "SiliconFlow", "https://api.siliconflow.com/v1", "https://cloud.siliconflow.com/account/ak"),
        ConnectionPreset("xai", "xAI", "https://api.x.ai/v1", "https://console.x.ai"),
        ConnectionPreset("fireworks-ai", "Fireworks AI", "https://api.fireworks.ai/inference/v1", "https://fireworks.ai/account/api-keys"),
        ConnectionPreset("cerebras", "Cerebras", "https://api.cerebras.ai/v1", "https://cloud.cerebras.ai"),
        ConnectionPreset("deepinfra", "DeepInfra", "https://api.deepinfra.com/v1/openai", "https://deepinfra.com/dash/api_keys"),
        ConnectionPreset("nebius", "Nebius", "https://api.tokenfactory.nebius.com/v1", "https://tokenfactory.nebius.com"),
        ConnectionPreset("lmstudio", "LM Studio", "http://127.0.0.1:1234/v1", "https://lmstudio.ai/docs", local = true),
        ConnectionPreset("llamacpp", "llama.cpp", "http://127.0.0.1:8080/v1", "https://github.com/ggml-org/llama.cpp", local = true),
        ConnectionPreset("vllm", "vLLM", "http://127.0.0.1:8000/v1", "https://docs.vllm.ai", local = true),
        ConnectionPreset("localai", "LocalAI", "http://127.0.0.1:8080/v1", "https://localai.io", local = true),
        ConnectionPreset("jan", "Jan", "http://127.0.0.1:1337/v1", "https://docs.jan.ai/desktop/api-server", local = true,
            reviewed = "2026-12-24")
    )
    val custom = ConnectionPreset("custom", "OpenAI-compatible", "", "")
    val all = popular + others + custom
    fun get(id: String) = all.firstOrNull { it.id == id } ?: custom
}
