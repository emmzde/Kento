package dev.kento.llm

import kotlinx.serialization.json.*
import okio.BufferedSource

/** Decode one request at a time. No mutable stream state is shared across concurrent model comparisons. */
internal class Decoder(
    private val adapter: Adapter,
    private val request: LlmRequest,
    private val send: (LlmEvent) -> Unit
) {
    private val profile = adapter.profile
    private val strict = adapter.provider == "refuseless"
    private val flexible = !adapter.native
    private val textMode = profile.toolMode == "text" && request.hasTools() && request.toolChoice != "none"
    private val toolBuffer = StringBuilder()
    private var pendingText = textMode
    private val body = Utf8Mender()
    private val thoughts = Utf8Mender()
    private val fragments = sortedMapOf<Int, Fragment>()
    private val native = mutableListOf<JsonObject>()
    private val annotations = mutableSetOf<Pair<String, String>>()
    private val tagParser = TagParser(profile.reasoningTags[0], profile.reasoningTags[1]) { value, thought ->
        if (thought) { observe("thoughts", "tags"); reasoning(value) } else text(value)
    }
    private val memory = StringBuilder()
    private var finish: String? = null
    private var terminal = false
    private var usage: Reported? = null
    private class Fragment(
        var id: String = "", var name: String = "", val arguments: StringBuilder = StringBuilder(),
        var initial: JsonObject? = null
    )

    private fun observe(field: String, value: String) {
        if (annotations.size < 24 && annotations.add(field to value)) send(LlmEvent.Observation(field, value))
    }

    private fun text(chunk: String) {
        val value = body.accept(chunk)
        if (value.isEmpty()) return
        if (pendingText) {
            toolBuffer.append(value)
            val start = toolBuffer.toString().trimStart()
            if (toolBuffer.length > 64 * 1024 || !("<tool_call>".startsWith(start) || start.startsWith("<tool_call>"))) {
                pendingText = false
                send(LlmEvent.Text(toolBuffer.toString()))
                toolBuffer.clear()
            }
        } else send(LlmEvent.Text(value))
    }

    private fun reasoning(chunk: String, summary: Boolean = false) {
        val value = thoughts.accept(chunk)
        if (value.isNotEmpty()) {
            if (adapter.provider in listOf("deepseek", "minimax", "moonshot", "kimi") || profile.replay == "always")
                memory.append(value)
            send(LlmEvent.Reasoning(value, summary))
        }
    }

    private fun textTool() {
        if (!pendingText || toolBuffer.isEmpty()) return
        val raw = toolBuffer.toString().trim()
        val obj = if (raw.startsWith("<tool_call>") && raw.endsWith("</tool_call>"))
            parseObject(raw.removePrefix("<tool_call>").removeSuffix("</tool_call>")) else null
        val name = obj?.str("name")
        val args = obj?.obj("arguments")
        if (obj?.keys == setOf("name", "arguments") && !name.isNullOrBlank() && args != null &&
            request.declarations().any { it.str("name") == name }) {
            send(LlmEvent.Function(ToolCall("kento_text", name, args.toString(), textMode = true)))
        } else send(LlmEvent.Text(toolBuffer.toString()))
    }

    fun read(source: BufferedSource) {
        val lines = StringBuilder()
        var billed = false
        fun event() {
            val item = lines.toString().trim()
            lines.clear()
            if (item.isEmpty() || terminal) return
            if (item == "[DONE]") {
                if (finish == null) finish = "stop"
                terminal = true
                return
            }
            val packet = parseObject(item) ?: throw ProtocolFailure("malformed")
            if (packet.containsKey("error") && packet["error"] !is JsonNull) {
                val error = packet.obj("error")
                val type = error?.str("code") ?: error?.str("type") ?: "stream_error"
                val status = when (type) {
                    "model_busy", "model_warming", "rate_limit_exceeded", "rate_limit_error" -> 429
                    "model_unavailable", "worker_unavailable", "upstream_error", "gateway_down", "gateway_error",
                    "overloaded_error" -> 503
                    "insufficient_credits", "insufficient_credits_for_hold", "key_budget_exceeded", "key_daily_budget_exceeded" -> 402
                    else -> type.toIntOrNull()
                }
                throw ProtocolFailure(type, error?.str("message") ?: packet.str("error").orEmpty(), status)
            }
            when (adapter.protocol) {
                "responses" -> responses(packet)
                "anthropic" -> anthropic(packet)
                "gemini" -> gemini(packet)
                "ollama" -> ollama(packet)
                else -> chat(packet)
            }
            if (!profile.stream) finish = finish ?: "stop"
        }
        try {
            while (!terminal) {
                val line = Utf8Lines.read(source) ?: break
                when {
                    line.isBlank() -> event()
                    line.startsWith("data:") -> {
                        // Most providers send one JSON value per data line. Support true multi-line events too.
                        if (lines.isNotEmpty() && (lines.toString().trim() == "[DONE]" ||
                                parseObject(lines.toString()) != null)) event()
                        if (lines.isNotEmpty()) lines.append('\n')
                        lines.append(line.substring(5).trimStart())
                    }
                    !strict && (line.trimStart().startsWith("{") || lines.isNotEmpty() && !profile.stream) -> {
                        if (lines.isNotEmpty()) lines.append('\n')
                        lines.append(line)
                        if (profile.stream || parseObject(lines.toString()) != null) event()
                    }
                    line.trimStart().startsWith("<") -> throw ProtocolFailure("html")
                }
                if (lines.length > 8 * 1024 * 1024) throw ProtocolFailure("event_too_large")
            }
            event()
            if (finish == null) throw ProtocolFailure("cut")
            tagParser.finish()
            textTool()
            val replay = when {
                memory.isNotEmpty() -> listOf(buildJsonObject { put("reasoning_content", memory.toString()) })
                adapter.protocol == "gemini" && native.none { it.str("thoughtSignature") != null } -> emptyList()
                else -> native
            }
            val opaque = replay.takeIf { it.isNotEmpty() && profile.replay != "never" }?.let {
                buildJsonObject { put("protocol", adapter.protocol); put("model", request.model); put("blocks", JsonArray(it)) }
            }
            if (opaque != null) send(LlmEvent.Replay(opaque.toString()))
            if (fragments.isNotEmpty() && profile.toolMode == "native") {
                var emitted = false
                for ((index, part) in fragments) {
                    if (part.name.isBlank()) continue
                    val args = Utf8Mender().let { it.accept(part.arguments.toString()) + it.finish() }
                    val id = part.id.ifEmpty { if (adapter.protocol == "chat") "call_$index" else "kento_$index" }
                    val value = args.ifBlank { part.initial?.toString() ?: "{}" }
                    send(LlmEvent.Function(ToolCall(id, part.name, value, opaque)))
                    emitted = true
                }
                if (!emitted) throw ProtocolFailure("incomplete_tool")
            }
            usage?.let { billed = true; send(LlmEvent.Accounting(it)) }
            send(LlmEvent.End(finish ?: "stop"))
        } finally {
            thoughts.finish().takeIf(String::isNotEmpty)?.let { send(LlmEvent.Reasoning(it)) }
            body.finish().takeIf(String::isNotEmpty)?.let { send(LlmEvent.Text(it)) }
            // A later disconnect must not erase metering already supplied by the provider.
            if (!billed) usage?.let { send(LlmEvent.Accounting(it)) }
        }
    }

    private fun fragment(item: JsonObject, order: Int) {
        val f = item.obj("function") ?: item
        val explicit = item.count("index")?.toInt() ?: f.count("index")?.toInt()
        if (strict && explicit == null) return
        val id = item.str("id").orEmpty()
        val idx = explicit ?: if (id.isEmpty()) order else fragments.entries.firstOrNull { it.value.id == id }?.key
            ?: if (fragments.containsKey(order)) (fragments.keys.maxOrNull() ?: -1) + 1 else order
        val part = fragments.getOrPut(idx) { Fragment() }
        if (id.isNotEmpty()) part.id = id
        f.str("name")?.takeIf(String::isNotBlank)?.let { part.name = it }
        f.str("arguments")?.let { part.arguments.append(it) }
        if (!strict) f.obj("arguments")?.let { part.initial = it }
        if (part.arguments.length > 1024 * 1024 || fragments.size > 128) throw ProtocolFailure("event_too_large")
    }

    private fun chat(packet: JsonObject) {
        val m = packet.obj("usage") ?: if (strict) null else packet.obj("x_groq")?.obj("usage")
        val fields = profile.usageFields
        fun count(name: String) = packet.at(fields[name])?.toLongOrNull()?.takeIf { it >= 0 }
        val input = count("input") ?: m?.count("prompt_tokens")
            ?: if (strict) null else m?.count("input_tokens")
        val output = count("output") ?: m?.count("completion_tokens")
            ?: if (strict) null else m?.count("output_tokens")
        val cached = count("cached") ?: m?.obj("prompt_tokens_details")?.count("cached_tokens")
            ?: if (!strict) m?.count("prompt_cache_hit_tokens") ?: m?.count("cache_read_input_tokens") else null
        val effort = count("reasoning") ?: m?.obj("completion_tokens_details")?.count("reasoning_tokens")
            ?: if (!strict) m?.count("reasoning_tokens") else null
        val write = count("cacheWrite") ?: m?.obj("prompt_tokens_details")?.count("cache_write_tokens")
            ?: m?.count("cache_creation_input_tokens")
        val cost = when {
            adapter.provider == "openrouter" -> m?.num("cost")
            profile.currency.equals("USD", true) -> packet.at(fields["cost"])?.toDoubleOrNull()
            adapter.provider == "openuncensored" -> packet.obj("ou")?.num("cost_usd")
            else -> null
        }?.takeIf { it.isFinite() && it >= 0.0 }
        if ((input ?: 0) > 0 || (output ?: 0) > 0 || cost != null) {
            usage = Reported(input ?: usage?.input ?: 0, output ?: usage?.output ?: 0, cached ?: usage?.cached ?: 0,
                effort ?: usage?.reasoning ?: 0, cost ?: usage?.charged, write ?: usage?.cacheWrite ?: 0)
            if (cached != null) observe("cache", "reported")
        }
        val option = packet.items("choices").firstOrNull()
            ?: if (flexible && "message" in packet) packet else return
        val delta = option.obj("delta") ?: if (strict) null else option.obj("message")
        if (delta != null) {
            val field = listOf(profile.reasoningField, "reasoning", "reasoning_content", "thinking")
                .firstOrNull { it.isNotEmpty() && (!strict || it != "thinking") && !delta.str(it).isNullOrEmpty() }
            if (field != null) {
                val chunk = delta.str(field).orEmpty()
                if (field == "reasoning_content" && flexible && profile.replay == "auto" &&
                    adapter.provider !in listOf("minimax", "moonshot", "kimi")) memory.append(chunk)
                reasoning(chunk)
                observe("thoughts", field)
            }
            if (!strict) delta.items("reasoning_details").forEach { part ->
                if (field == null) (part.str("text") ?: part.str("summary"))?.let { reasoning(it, true) }
                native += part
                observe("thoughts", "reasoning_details")
            }
            delta.str("content")?.let { if (flexible) tagParser.accept(it) else text(it) }
            if (!strict) delta.items("content").forEach { part ->
                when (part.str("type")) {
                    "thinking", "reasoning" -> {
                        part.str("thinking")?.let { reasoning(it) }
                        part.str("text")?.let { reasoning(it) }
                        part.items("thinking").forEach { it.str("text")?.let { chunk -> reasoning(chunk) } }
                    }
                    else -> part.str("text")?.let(::text)
                }
            }
            delta.items("tool_calls").forEachIndexed { i, f -> fragment(f, i) }
            if (flexible) delta.obj("function_call")?.let { observe("tool_choice", "legacy"); fragment(it, 0) }
        }
        when (val reason = option.str("finish_reason")) {
            null -> if (!strict && option.obj("message") != null && option.obj("delta") == null) finish = "stop"
            "length", "max_tokens" -> throw ProtocolFailure("length")
            "content_filter" -> throw ProtocolFailure("filtered")
            else -> finish = reason
        }
    }

    private fun responses(packet: JsonObject) {
        val index = packet.count("output_index")?.toInt() ?: 0
        fun item(row: JsonObject, i: Int) {
            when (row.str("type")) {
                "function_call" -> {
                    val part = fragments.getOrPut(i) { Fragment() }
                    row.str("call_id")?.let { part.id = it }
                    row.str("name")?.let { part.name = it }
                    row.str("arguments")?.takeIf(String::isNotEmpty)?.let { part.arguments.clear(); part.arguments.append(it) }
                }
                "reasoning" -> if (row.str("encrypted_content") != null &&
                    native.none { it.str("id") == row.str("id") }) native += row
            }
        }
        when (packet.str("type")) {
            "response.output_text.delta", "response.refusal.delta" -> packet.str("delta")?.let(::text)
            "response.reasoning_summary_text.delta" -> packet.str("delta")?.let { reasoning(it, true) }
            "response.output_item.added", "response.output_item.done" -> packet.obj("item")?.let { item(it, index) }
            "response.function_call_arguments.delta" ->
                packet.str("delta")?.let { fragments.getOrPut(index) { Fragment() }.arguments.append(it) }
            "response.function_call_arguments.done" -> packet.str("arguments")?.let {
                fragments.getOrPut(index) { Fragment() }.arguments.apply { clear(); append(it) }
            }
            "response.incomplete" -> throw ProtocolFailure("length")
            "response.failed", "error" -> throw ProtocolFailure("stream_error",
                packet.obj("response")?.obj("error")?.str("message") ?: packet.str("message").orEmpty())
            else -> {
                val result = packet.obj("response") ?: packet
                if (packet.str("type") == "response.completed" || result.str("status") == "completed" || !profile.stream) {
                    result.items("output").forEachIndexed { i, row ->
                        item(row, i)
                        if (!profile.stream) row.items("content").forEach { it.str("text")?.let(::text) }
                    }
                    result.obj("usage")?.let { m ->
                        usage = Reported(m.count("input_tokens") ?: 0, m.count("output_tokens") ?: 0,
                            m.obj("input_tokens_details")?.count("cached_tokens") ?: 0,
                            m.obj("output_tokens_details")?.count("reasoning_tokens") ?: 0)
                    }
                    finish = "stop"
                    terminal = true
                }
            }
        }
    }

    private val signed = sortedMapOf<Int, Signed>()
    private class Signed(val text: StringBuilder = StringBuilder(), val signature: StringBuilder = StringBuilder())
    private fun anthropic(packet: JsonObject) {
        val index = packet.count("index")?.toInt() ?: 0
        val delta = packet.obj("delta")
        val m = packet.obj("usage") ?: packet.obj("message")?.obj("usage")
        if (m != null) {
            val read = m.count("cache_read_input_tokens") ?: usage?.cached ?: 0
            val write = m.count("cache_creation_input_tokens") ?: usage?.cacheWrite ?: 0
            usage = Reported(m.count("input_tokens")?.let { it + read + write } ?: usage?.input ?: 0,
                m.count("output_tokens") ?: usage?.output ?: 0, read, 0, cacheWrite = write)
        }
        fun block(row: JsonObject, i: Int) {
            when (row.str("type")) {
                "tool_use" -> fragments[i] = Fragment(row.str("id").orEmpty(), row.str("name").orEmpty(), initial = row.obj("input"))
                "thinking" -> {
                    val entry = signed.getOrPut(i) { Signed() }
                    row.str("thinking")?.let { entry.text.append(it); reasoning(it) }
                    row.str("signature")?.let { entry.signature.append(it) }
                }
                "redacted_thinking" -> native += row
                "text" -> row.str("text")?.let(::text)
            }
        }
        fun finishBlock(i: Int) {
            val entry = signed.remove(i) ?: return
            if (entry.signature.isNotEmpty()) native += buildJsonObject {
                put("type", "thinking"); put("thinking", entry.text.toString()); put("signature", entry.signature.toString())
            }
        }
        when (packet.str("type")) {
            "content_block_start" -> packet.obj("content_block")?.let { block(it, index) }
            "content_block_delta" -> when (delta?.str("type")) {
                "text_delta" -> delta.str("text")?.let(::text)
                "thinking_delta" -> delta.str("thinking")?.let {
                    signed.getOrPut(index) { Signed() }.text.append(it); reasoning(it)
                }
                "signature_delta" -> delta.str("signature")?.let { signed.getOrPut(index) { Signed() }.signature.append(it) }
                "input_json_delta" -> delta.str("partial_json")?.let { fragments.getOrPut(index) { Fragment() }.arguments.append(it) }
            }
            "content_block_stop" -> finishBlock(index)
            "message_delta" -> if (delta?.str("stop_reason") == "max_tokens") throw ProtocolFailure("length")
            "message_stop" -> { signed.keys.toList().forEach(::finishBlock); finish = "stop"; terminal = true }
            "message" -> packet.items("content").forEachIndexed { i, row -> block(row, i); finishBlock(i) }
        }
    }

    private fun gemini(packet: JsonObject) {
        if (packet.obj("promptFeedback")?.str("blockReason") != null) throw ProtocolFailure("filtered")
        packet.obj("usageMetadata")?.let { m ->
            val thoughts = m.count("thoughtsTokenCount") ?: 0
            usage = Reported(m.count("promptTokenCount") ?: 0, (m.count("candidatesTokenCount") ?: 0) + thoughts,
                m.count("cachedContentTokenCount") ?: 0, thoughts)
        }
        val c = packet.items("candidates").firstOrNull() ?: return
        c.obj("content")?.items("parts")?.forEach { part ->
            if (part["functionCall"] != null || part["text"] != null || part["thoughtSignature"] != null) native += part
            part.str("text")?.let { if (part.bool("thought") == true) reasoning(it, true) else text(it) }
            part.obj("functionCall")?.let { fn ->
                fragments[fragments.size] = Fragment(fn.str("id").orEmpty(), fn.str("name").orEmpty(), initial = fn.obj("args"))
            }
        }
        c.str("finishReason")?.let { reason ->
            when (reason) {
                "MAX_TOKENS" -> throw ProtocolFailure("length")
                "SAFETY", "BLOCKLIST", "PROHIBITED_CONTENT", "RECITATION" -> throw ProtocolFailure("filtered")
                "MALFORMED_FUNCTION_CALL" -> throw ProtocolFailure("incomplete_tool")
                else -> finish = reason
            }
        }
    }

    private fun ollama(packet: JsonObject) {
        packet.obj("message")?.let { m ->
            m.str("thinking")?.let { reasoning(it) }
            m.str("content")?.let(::text)
            m.items("tool_calls").forEachIndexed { i, f -> fragment(f, i) }
        }
        if (packet.bool("done") == true) {
            if (packet.str("done_reason") == "length") throw ProtocolFailure("length")
            val count = packet.count("eval_count") ?: 0
            usage = Reported(packet.count("prompt_eval_count") ?: 0, count, 0, 0, evalDurationNs = packet.count("eval_duration") ?: 0,
                evalCount = count)
            finish = packet.str("done_reason") ?: "stop"
            terminal = true
        }
    }
}

/** Hold only a possible tag prefix between events; never delay normal text until the end of a long answer. */
private class TagParser(private val open: String, private val close: String, private val emit: (String, Boolean) -> Unit) {
    private var buffer = ""
    private var inside = false
    fun accept(piece: String) {
        buffer += piece
        while (buffer.isNotEmpty()) {
            val tag = if (inside) close else open
            val i = buffer.indexOf(tag)
            if (i >= 0) {
                if (i > 0) emit(buffer.substring(0, i), inside)
                buffer = buffer.substring(i + tag.length)
                inside = !inside
            } else {
                val n = (minOf(tag.length - 1, buffer.length) downTo 1).firstOrNull {
                    buffer.endsWith(tag.take(it))
                } ?: 0
                if (buffer.length > n) emit(buffer.dropLast(n), inside)
                buffer = buffer.takeLast(n)
                return
            }
        }
    }
    fun finish() {
        if (buffer.isNotEmpty()) emit(buffer, inside)
        buffer = ""
    }
}
