package dev.kento.llm

import kotlinx.serialization.json.*

private fun JsonArrayBuilder.part(type: String, field: String, value: String) {
    add(buildJsonObject { put("type", type); put(field, value) })
}

internal fun responses(r: LlmRequest, p: Compatibility) = buildJsonObject {
    put("model", r.model)
    put("stream", p.stream)
    put("store", false)
    putJsonArray("input") {
        for (t in r.turns) {
            if (t.role == "tool") {
                add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", t.callId.orEmpty())
                    if (t.images.isEmpty()) put("output", t.content)
                    else putJsonArray("output") {
                        part("input_text", "text", t.content)
                        t.images.forEach { part("input_image", "image_url", it) }
                    }
                })
                continue
            }
            if (p.replay != "never") t.blocks("responses", r.model)
                .filter { it.str("type") == "reasoning" && it.str("encrypted_content") != null }
                .forEach { add(it) }
            if (t.content.isNotEmpty() || t.calls.isEmpty()) add(buildJsonObject {
                put("role", if (t.role == "system") p.systemRole else t.role)
                if (t.images.isEmpty() && t.files.isEmpty()) put("content", t.content)
                else putJsonArray("content") {
                    if (t.content.isNotEmpty()) part("input_text", "text", t.content)
                    t.images.forEach { part("input_image", "image_url", it) }
                    t.files.forEachIndexed { i, uri -> add(buildJsonObject {
                        put("type", "input_file"); put("filename", "document$i.pdf"); put("file_data", uri)
                    }) }
                }
            })
            t.calls.forEach { c -> add(buildJsonObject {
                put("type", "function_call"); put("call_id", c.id); put("name", c.name); put("arguments", c.arguments)
            }) }
        }
    }
    val g = r.params
    g.output?.let { put("max_output_tokens", it) }
    g.effort?.let { level ->
        val off = level == "off" || level == "none"
        putJsonObject("reasoning") {
            put("effort", if (off) "none" else level)
            if (!off) put("summary", "auto")
        }
        if (!off) putJsonArray("include") { add("reasoning.encrypted_content") }
    }
    if (g.effort in setOf(null, "off", "none")) {
        if (g.supports("temperature")) g.temperature?.let { put("temperature", it) }
        if (g.supports("top_p")) g.topP?.let { put("top_p", it) }
    }
    if (r.hasTools()) {
        putJsonArray("tools") {
            r.declarations().forEach { fn ->
                add(buildJsonObject {
                    put("type", "function")
                    fn.forEach { (k, v) -> put(k, v) }
                    if ("strict" !in fn) put("strict", false)
                })
            }
        }
        r.toolChoice?.let { choice ->
            if (choice in listOf("auto", "required", "none")) put("tool_choice", choice)
            else putJsonObject("tool_choice") { put("type", "function"); put("name", choice) }
        }
    }
}

private fun attachment(uri: String, type: String) = buildJsonObject {
    put("type", type)
    putJsonObject("source") {
        if (uri.startsWith("data:")) {
            put("type", "base64"); put("media_type", uri.mime()); put("data", uri.dataBytes())
        } else { put("type", "url"); put("url", uri) }
    }
}

/** Join adjacent roles, especially multiple tool_result parts for parallel calls. */
private fun grouped(rows: List<Pair<String, List<JsonObject>>>, field: String) = buildJsonArray {
    val parts = mutableListOf<JsonObject>()
    var role = ""
    fun flush() {
        if (parts.isEmpty()) return
        add(buildJsonObject { put("role", role); put(field, JsonArray(parts.toList())) })
        parts.clear()
    }
    for ((who, group) in rows) {
        if (role != who) flush()
        role = who
        parts.addAll(group)
    }
    flush()
}

internal fun anthropic(r: LlmRequest, p: Compatibility) = buildJsonObject {
    put("model", r.model)
    put("stream", p.stream)
    val g = r.params
    val limit = g.output ?: 4096
    put("max_tokens", limit)
    val cache = buildJsonObject { put("type", "ephemeral") }
    val system = r.system()
    if (system.isNotBlank()) putJsonArray("system") {
        add(buildJsonObject { put("type", "text"); put("text", system); put("cache_control", cache) })
    }
    val rows = r.conversation().map { t ->
        val role = if (t.role == "assistant") "assistant" else "user"
        val content = buildList {
            if (t.role == "tool") {
                add(buildJsonObject {
                    put("type", "tool_result"); put("tool_use_id", t.callId.orEmpty())
                    if (t.images.isEmpty()) put("content", t.content)
                    else putJsonArray("content") {
                        part("text", "text", t.content)
                        t.images.forEach { add(attachment(it, "image")) }
                    }
                })
            } else {
                if (p.replay != "never") addAll(t.blocks("anthropic", r.model).filter {
                    it.str("type") in setOf("thinking", "redacted_thinking")
                })
                t.files.forEach { add(attachment(it, "document")) }
                t.images.forEach { add(attachment(it, "image")) }
                if (t.content.isNotBlank()) add(buildJsonObject { put("type", "text"); put("text", t.content) })
                for (c in t.calls) add(buildJsonObject {
                    put("type", "tool_use"); put("id", c.id); put("name", c.name); put("input", c.args())
                })
            }
        }
        role to content
    }
    put("messages", grouped(rows, "content"))
    val thinking = g.effort !in listOf(null, "off", "none")
    val adaptive = Regex("""claude-(?:opus|sonnet|haiku|fable|mythos)-(?:4[-.][6-9]|[5-9])""").containsMatchIn(r.model)
    if (thinking && adaptive) {
        putJsonObject("thinking") { put("type", "adaptive") }
        putJsonObject("output_config") { put("effort", g.effort!!) }
    } else if (thinking && limit > 1024) {
        putJsonObject("thinking") {
            put("type", "enabled"); put("budget_tokens", g.value().coerceIn(1024, limit - 1))
        }
    } else if (!adaptive) {
        if (g.temperature != null && g.supports("temperature")) put("temperature", g.temperature.coerceIn(0.0, 1.0))
        else if (g.supports("top_p")) g.topP?.let { put("top_p", it) }
        if (g.supports("top_k")) g.topK?.let { put("top_k", it) }
    }
    if (r.hasTools()) {
        val declarations = r.declarations()
        putJsonArray("tools") {
            for ((i, fn) in declarations.withIndex()) add(buildJsonObject {
                put("name", fn.str("name").orEmpty())
                fn.str("description")?.let { put("description", it) }
                put("input_schema", fn.obj("parameters") ?: emptyObject)
                if (i == declarations.lastIndex && system.isBlank()) put("cache_control", cache)
            })
        }
        r.toolChoice?.let { choice ->
            putJsonObject("tool_choice") {
                when {
                    choice == "none" -> put("type", "none")
                    choice == "auto" || thinking -> put("type", "auto")
                    choice == "required" -> put("type", "any")
                    else -> { put("type", "tool"); put("name", choice) }
                }
            }
        }
    }
}

private fun JsonArrayBuilder.inlineData(uri: String) {
    add(buildJsonObject { putJsonObject("inlineData") {
        put("mimeType", uri.mime()); put("data", uri.dataBytes())
    } })
}

internal fun gemini(r: LlmRequest, p: Compatibility) = buildJsonObject {
    if (r.system().isNotBlank()) putJsonObject("systemInstruction") {
        putJsonArray("parts") { add(buildJsonObject { put("text", r.system()) }) }
    }
    val rows = r.conversation().map { t ->
        val role = if (t.role == "assistant") "model" else "user"
        val parts = buildJsonArray {
            if (t.role == "tool") {
                add(buildJsonObject { putJsonObject("functionResponse") {
                    put("name", r.functionName(t.callId) ?: t.callId.orEmpty())
                    t.callId?.takeUnless { it.startsWith("kento_") }?.let { put("id", it) }
                    put("response", parseObject(t.content) ?: buildJsonObject { put("result", t.content) })
                } })
            } else {
                val replay = if (p.replay == "never") emptyList() else t.blocks("gemini", r.model)
                // For a tool round the exact part and position of each thoughtSignature must be preserved.
                val exact = replay.isNotEmpty() && replay.mapNotNull { it.obj("functionCall")?.str("name") } == t.calls.map { it.name } &&
                    replay.filter { it.bool("thought") != true }.joinToString("") { it.str("text").orEmpty() } == t.content
                if (exact) replay.forEach { add(it) } else {
                    if (t.content.isNotBlank()) add(buildJsonObject { put("text", t.content) })
                    t.calls.forEach { call -> add(buildJsonObject {
                        putJsonObject("functionCall") {
                            put("name", call.name); put("args", call.args())
                            if (!call.id.startsWith("kento_")) put("id", call.id)
                        }
                        replay.firstOrNull { it.obj("functionCall")?.str("name") == call.name }?.str("thoughtSignature")
                            ?.let { put("thoughtSignature", it) }
                    }) }
                }
            }
            (t.images + t.files).forEach { inlineData(it) }
        }
        role to parts.filterIsInstance<JsonObject>()
    }
    put("contents", grouped(rows, "parts"))
    val g = r.params
    putJsonObject("generationConfig") {
        g.output?.let { put("maxOutputTokens", it) }
        if (g.supports("temperature")) g.temperature?.let { put("temperature", it) }
        if (g.supports("top_p")) g.topP?.let { put("topP", it) }
        if (g.supports("top_k")) g.topK?.let { put("topK", it) }
        if (g.supports("seed")) g.seed?.let { put("seed", it) }
        g.effort?.let { effort ->
            putJsonObject("thinkingConfig") {
                val off = effort in setOf("none", "off")
                if (r.model.contains("gemini-2.5")) {
                    put("thinkingBudget", if (off) 0 else g.value().coerceAtLeast(128))
                } else put("thinkingLevel", when (effort) {
                    "none", "off", "minimal" -> "MINIMAL"
                    "max", "xhigh" -> "HIGH"
                    else -> effort.uppercase()
                })
                put("includeThoughts", !off)
            }
        }
    }
    if (r.hasTools()) {
        putJsonArray("tools") { add(buildJsonObject {
            putJsonArray("functionDeclarations") {
                for (f in r.declarations()) add(buildJsonObject {
                    put("name", f.str("name").orEmpty())
                    f.str("description")?.let { put("description", it) }
                    f.obj("parameters")?.let { put("parametersJsonSchema", it) }
                })
            }
        }) }
        r.toolChoice?.let { choice ->
            putJsonObject("toolConfig") { putJsonObject("functionCallingConfig") {
                put("mode", when (choice) { "auto" -> "AUTO"; "none" -> "NONE"; else -> "ANY" })
                if (choice !in listOf("auto", "none", "required")) putJsonArray("allowedFunctionNames") { add(choice) }
            } }
        }
    }
}

internal fun ollama(r: LlmRequest, p: Compatibility) = buildJsonObject {
    put("model", r.model)
    put("stream", p.stream)
    putJsonArray("messages") {
        for (t in r.turns) add(buildJsonObject {
            put("role", t.role); put("content", t.content)
            if (t.images.isNotEmpty()) putJsonArray("images") { t.images.forEach { add(it.dataBytes()) } }
            if (t.role == "tool") r.functionName(t.callId)?.let { put("tool_name", it) }
            if (t.calls.isNotEmpty()) {
                if (t.reasoning.isNotBlank() && p.replay != "never") put("thinking", t.reasoning)
                putJsonArray("tool_calls") {
                    t.calls.forEachIndexed { i, call -> add(buildJsonObject {
                        putJsonObject("function") {
                            put("index", i); put("name", call.name); put("arguments", call.args())
                        }
                    }) }
                }
            }
        })
    }
    if (r.hasTools() && r.toolChoice != "none") put("tools", r.tools!!)
    val g = r.params
    g.effort?.let { level ->
        when {
            level in listOf("none", "off", "false") -> put("think", false)
            level == "true" || p.reasoning == "think" || g.supported?.contains("think_boolean") == true -> put("think", true)
            else -> put("think", level)
        }
    }
    putJsonObject("options") {
        g.context?.let { put("num_ctx", it) }
        g.output?.let { put("num_predict", it) }
        g.temperature?.let { put("temperature", it) }
        g.topP?.let { put("top_p", it) }
        g.topK?.let { put("top_k", it) }
        g.minP?.let { put("min_p", it) }
        g.seed?.let { put("seed", it) }
        g.repetitionPenalty?.let { put("repeat_penalty", it) }
        g.frequencyPenalty?.let { put("frequency_penalty", it) }
        g.presencePenalty?.let { put("presence_penalty", it) }
    }
}
