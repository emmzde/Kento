package dev.kento.llm

import kotlinx.serialization.json.*

/**
 * Learn only from direct parameter errors, never a transient failure or unrelated prose.
 * Rules are declarative values, scoped to one connection + model and committed only after successful replay.
 */
object Learning {
    private val adjustable = setOf("temperature", "top_p", "top_k", "min_p", "repetition_penalty",
        "presence_penalty", "frequency_penalty", "random_seed", "seed", "reasoning_effort", "reasoning",
        "thinking_budget", "thinking", "enable_thinking", "chat_template_kwargs", "parallel_tool_calls")
    private val unsupported = Regex("""not (?:supported|allowed|permitted)|unsupported|unknown (?:argument|field|parameter)|unrecognized|unexpected (?:keyword|field)|extra_forbidden|extra inputs|does not support|不支持|未知参数|不允许|无效的参数""")

    /** Hints must be advertised, not guessed from a model name or an arbitrary server string. */
    fun declaredRules(model: ModelInfo): List<String> = buildList {
        declaredModelProtocol(model.raw)?.let { add("protocol:$it") }
        val accepted = model.parameters ?: return@buildList
        val style = when {
            "enable_thinking" in accepted -> "enable_thinking"
            "chat_template_kwargs" in accepted -> "template"
            "thinking" in accepted -> "thinking"
            "reasoning" in accepted -> "reasoning"
            "reasoning_effort" in accepted -> "effort"
            "thinking_budget" in accepted -> "budget"
            "think" in accepted -> "think"
            else -> null
        }
        if (style != null) add("reasoning:$style")
        if ("max_completion_tokens" in accepted && "max_tokens" !in accepted) add("output:max_completion_tokens")
        if ("functions" in accepted && "tools" !in accepted) add("tool_choice:legacy")
    }

    private val toolsFailure = Regex(
        """(?:does not support|not support|unsupported|unknown (?:parameter|field)|unrecognized (?:parameter|field))[\s:'\"_-]*(?:the\s+)?(?:tools?\b|function calling|tool calling)|(?:tools?\b|function calling|tool calling)[\s:'\"_-]*(?:(?:is|are|currently)\s+){0,2}(?:not (?:supported|allowed|permitted)|unsupported)|不支持(?:工具调用|函数调用|tools)"""
    )

    private fun rejectsTools(raw: String): Boolean {
        val root = parseObject(raw)
        val error = root?.obj("error")
        val parameter = error?.str("param") ?: root?.items("detail")?.firstOrNull()?.strings("loc")?.lastOrNull()
        if (parameter != null) return parameter == "tools" && unsupported.containsMatchIn(raw)
        if ("tool_choice" in raw || "reasoning_content" in raw) return false
        return toolsFailure.containsMatchIn(raw)
    }

    fun classify(raw: String): String? {
        val msg = raw.lowercase()
        return when {
            "没有可用渠道" in msg || "无可用渠道" in msg || "no available channel" in msg -> "no_channel"
            "insufficient_quota" in msg || "insufficient balance" in msg || "余额不足" in msg ||
                "额度不足" in msg || "配额不足" in msg -> "insufficient_quota"
            "expired key" in msg || "expired api key" in msg || "令牌已过期" in msg -> "key_expired"
            "unsupported_country_region_territory" in msg || "unsupported region" in msg -> "region"
            "invalid api key" in msg || "invalid_api_key" in msg || "无效的令牌" in msg -> "invalid_key"
            "overloaded" in msg || "上游负载" in msg -> "model_busy"
            "rate_limit" in msg || "请求过于频繁" in msg -> "rate_limit_exceeded"
            "maximum context" in msg || "context_length" in msg || "context window" in msg -> "context"
            rejectsTools(msg) -> "unsupported_tools"
            else -> null
        }
    }

    fun correction(status: Int, raw: String, p: Compatibility): String? {
        if (!p.autoTune || status !in setOf(400, 422)) return null
        val lower = raw.lowercase()
        val custom = p.errors.entries.firstOrNull { lower.contains(it.key.lowercase()) }?.value
        if (custom != null) return custom.takeIf { it.startsWith("omit:") && it.substringAfter(':') in adjustable }
        val obj = parseObject(raw)
        val error = obj?.obj("error")
        val path = obj?.items("detail")?.firstOrNull()?.strings("loc")?.lastOrNull()
        val param = (error?.str("param") ?: path)?.lowercase()
        if ("reasoning_content" in lower && ("must" in lower || "missing" in lower || "required" in lower || "必须" in lower))
            return "replay:always"
        if ("max_completion_tokens" in lower && "max_tokens" in lower) {
            return if (param == "max_completion_tokens" || "use max_tokens" in lower ||
                "use 'max_tokens'" in lower) "output:max_tokens" else "output:max_completion_tokens"
        }
        if ("developer" in lower && "system" in lower && "role" in lower) return "role:developer"
        if ("image" in lower) {
            val limit = Regex("""(?:at most|maximum(?: of)?|up to|only)\s+(\d{1,3})\s+images?\b""")
                .find(lower)?.groupValues?.get(1)?.toIntOrNull()
            if (limit != null && limit in 1..128) return "images:$limit"
        }
        if (!unsupported.containsMatchIn(lower)) return null
        if (param == "stream_options" || "stream_options" in lower) return "stream_options:off"
        if (param == "max_tokens" || "max_tokens" in lower) return "output:max_completion_tokens"
        if (param == "max_completion_tokens" || "max_completion_tokens" in lower) return "output:max_tokens"
        if (param == "tool_choice" || "tool_choice" in lower) return "tool_choice:omit"
        if ("system" in lower && ("role" in lower || "message" in lower)) return "role:user"
        val key = param ?: adjustable.firstOrNull { Regex("""\b$it\b""").containsMatchIn(lower) }
        return key?.takeIf(adjustable::contains)?.let { "omit:$it" }
    }

    fun apply(base: Compatibility, rules: Collection<String>): Compatibility {
        if (!base.autoTune) return base.validate()
        var p = base
        for (rule in rules) {
            val key = rule.substringAfter(':')
            if (base.evidence[rule.substringBefore(':')]?.source == "manual") continue
            p = when {
                rule.startsWith("reasoning:") && base.reasoning == "auto" -> p.copy(reasoning = key)
                rule.startsWith("images:") && base.maxImages == null -> p.copy(maxImages = key.toIntOrNull())
                rule.startsWith("output:") && base.outputField.isEmpty() -> p.copy(outputField = key)
                rule == "stream_options:off" && base.streamOptions == null -> p.copy(streamOptions = false)
                rule.startsWith("role:") && base.systemRole == "system" -> p.copy(systemRole = key)
                rule == "tool_choice:omit" && base.toolChoice == "auto" -> p.copy(toolChoice = "omit")
                rule == "tool_choice:legacy" && base.toolChoice == "auto" -> p.copy(toolChoice = "legacy")
                rule == "replay:always" && base.replay == "auto" -> p.copy(replay = "always")
                rule.startsWith("omit:") && key in adjustable && key !in base.extra && key !in base.rename &&
                    base.reasoningLevels.isEmpty() -> p.copy(omit = p.omit + key)
                rule.startsWith("protocol:") && base.protocol == "auto" -> p.copy(protocol = key)
                else -> p
            }
        }
        return p.validate()
    }
}
