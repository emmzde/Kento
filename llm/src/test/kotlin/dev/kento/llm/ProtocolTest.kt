package dev.kento.llm

import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    private val input = listOf(Turn("system", "Keep."), Turn("user", "Question"))
    private val tools = Json.parseToJsonElement("""[{"type":"function","function":{"name":"sum","description":"Add.",
        "parameters":{"type":"object","properties":{"a":{"type":"integer"}}}}}]""").jsonArray
    private fun request(model: String = "model") = LlmRequest(model, input, tools, "sum",
        GenParams(temperature = 0.2, topP = 0.9, output = 4096, effort = "high", seed = 8, context = 8192))
    private fun Adapter.decode(content: String, request: LlmRequest = request()): List<LlmEvent> =
        buildList { stream(request, Buffer().writeUtf8(content), ::add) }

    private fun sse(vararg packets: String) = packets.joinToString("\n\n", postfix = "\n\n") { "data: $it" }
    private fun List<LlmEvent>.text() = filterIsInstance<LlmEvent.Text>().joinToString("") { it.value }
    private fun List<LlmEvent>.thinking() = filterIsInstance<LlmEvent.Reasoning>().joinToString("") { it.value }
    private fun List<LlmEvent>.calls() = filterIsInstance<LlmEvent.Function>().map { it.call }
    private fun List<LlmEvent>.usage() = filterIsInstance<LlmEvent.Accounting>().single().value
    private fun follow(r: LlmRequest, events: List<LlmEvent>): LlmRequest {
        val assistant = Turn("assistant", events.text(), calls = events.calls(), reasoning = events.thinking())
        return r.copy(turns = r.turns + assistant + events.calls().map { Turn("tool", "9", callId = it.id) }, toolChoice = "none")
    }

    @Test fun refOriginalByteSnapshot() {
        val turns = input + Turn("assistant", "", calls = listOf(ToolCall("c", "sum", "{}")), reasoning = "prior") +
            Turn("tool", "result", listOf("data:image/jpeg;base64,abcd"), callId = "c")
        val body = Adapter("refuseless").payload(LlmRequest("model", turns, tools = tools, toolChoice = "none",
            params = GenParams(0.1, 0.6, 32, 0.04, 512, 0.5, 0.2, 1.1, 7, "high")))
        val reference = """{"model":"model","messages":[{"role":"system","content":"Keep."},{"role":"user","content":"Question"},{"role":"assistant","content":"","reasoning_content":"prior","tool_calls":[{"id":"c","type":"function","function":{"name":"sum","arguments":"{}"}}]},{"role":"tool","content":[{"type":"text","text":"result"},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,abcd"}}],"tool_call_id":"c"}],"stream":true,"stream_options":{"include_usage":true},"temperature":0.1,"max_tokens":512,"top_p":0.6,"top_k":32,"min_p":0.04,"frequency_penalty":0.5,"presence_penalty":0.2,"repetition_penalty":1.1,"seed":7,"reasoning_effort":"high","tools":[{"type":"function","function":{"name":"sum","description":"Add.","parameters":{"type":"object","properties":{"a":{"type":"integer"}}}}}],"tool_choice":"none"}"""
        assertArrayEquals(reference.toByteArray(), body.toString().toByteArray())
    }

    @Test fun completionsDialectsAndArguments() {
        val prior = request().copy(turns = listOf(Turn("assistant", "prior", reasoning = "R")) + input)
        val deep = Adapter("deepseek").payload(prior)
        assertEquals("enabled", deep.obj("thinking")!!.str("type"))
        assertEquals("R", deep.items("messages").first().str("reasoning_content"))
        assertFalse("temperature" in deep)
        assertNull(Adapter("deepseek").payload(prior.copy(tools = null)).items("messages").first().str("reasoning_content"))
        val groq = Adapter("groq").payload(request("openai/gpt-oss-20b"))
        assertEquals(true, groq.bool("include_reasoning")); assertFalse("reasoning_format" in groq)
        assertEquals("parsed", Adapter("groq").payload(request()).str("reasoning_format"))
        val router = Adapter("openrouter").payload(request().copy(params = GenParams(supported = setOf("top_p"),
            topP = .3, temperature = .99, topK = 9, effort = "high")))
        assertFalse("temperature" in router || "top_k" in router)
        assertEquals("high", router.obj("reasoning")!!.str("effort"))
        val mistral = Adapter("mistral")
        assertEquals(8L, mistral.payload(prior).count("random_seed"))
        val out = mistral.decode(sse(
            """{"choices":[{"delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"a"}]},{"type":"text","text":"b"}]}}]}""",
            """{"choices":[{"delta":{"content":"!"},"finish_reason":"stop"}]}"""))
        assertEquals("a", out.thinking()); assertEquals("b!", out.text())
    }

    @Test fun responsesOrderingEncryptedReplayAndUsage() {
        val a = Adapter("openai")
        val r = request("gpt")
        val body = a.payload(r)
        assertEquals("responses", a.protocol)
        assertEquals("auto", body.obj("reasoning")!!.str("summary")); assertEquals(false, body.bool("store"))
        assertEquals("sum", body.items("tools").single().str("name"))
        assertEquals("sum", body.obj("tool_choice")!!.str("name"))
        assertFalse("messages" in body || "temperature" in body)
        val out = a.decode(sse(
            """{"type":"response.reasoning_summary_text.delta","delta":"Check"}""",
            """{"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"opaque","encrypted_content":"enc","summary":[]}}""",
            """{"type":"response.output_text.delta","delta":"Wait"}""",
            """{"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","call_id":"call_1","name":"sum","arguments":""}}""",
            """{"type":"response.function_call_arguments.delta","output_index":1,"delta":"{\"a\":"}""",
            """{"type":"response.function_call_arguments.delta","output_index":1,"delta":"9}"}""",
            """{"type":"response.completed","response":{"usage":{"input_tokens":20,"output_tokens":8,"input_tokens_details":{"cached_tokens":4},"output_tokens_details":{"reasoning_tokens":5}}}}"""
        ), r)
        assertEquals("Check", out.thinking()); assertEquals("Wait", out.text())
        assertEquals(Reported(20, 8, 4, 5), out.usage())
        assertEquals("""{"a":9}""", out.calls().single().arguments)
        val next = a.payload(follow(r, out))
        assertEquals("enc", next.items("input")[2].str("encrypted_content"))
        assertEquals("call_1", next.items("input").last().str("call_id"))
        assertFalse(a.payload(follow(r, out).copy(model = "another")).toString().contains("encrypted_content\":\"enc"))
        val media = a.payload(r.copy(turns = listOf(Turn("user", "doc", listOf("data:image/png;base64,A"),
            files = listOf("data:application/pdf;base64,B")))))
        assertEquals(listOf("input_text", "input_image", "input_file"), media.items("input").first().items("content").map { it.str("type") })
    }

    @Test fun anthropicSignedContentAndCacheBoundaries() {
        val a = Adapter("anthropic")
        val r = request("claude-sonnet-4-6")
        val body = a.payload(r)
        assertEquals("adaptive", body.obj("thinking")!!.str("type"))
        assertEquals("enabled", a.payload(request("claude-sonnet-4-5")).obj("thinking")!!.str("type"))
        assertEquals("ephemeral", body.items("system").first().obj("cache_control")!!.str("type"))
        assertEquals("auto", body.obj("tool_choice")!!.str("type"))
        val out = a.decode(sse(
            """{"type":"message_start","message":{"usage":{"input_tokens":10,"cache_read_input_tokens":20,"cache_creation_input_tokens":8}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"check"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"SIG"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"abc","name":"sum","input":{}}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"a\":9}"}}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":6}}""",
            """{"type":"message_stop"}"""
        ), r)
        assertEquals("check", out.thinking()); assertEquals(Reported(38, 6, 20, 0, cacheWrite = 8), out.usage())
        val next = a.payload(follow(r, out))
        assertEquals("SIG", next.items("messages")[1].items("content").first().str("signature"))
        assertEquals("abc", next.items("messages").last().items("content").first().str("tool_use_id"))
        assertEquals("9", next.items("messages")[1].items("content").last().obj("input")!!.str("a"))
    }

    @Test fun geminiKeepsEverySignatureOnItsOwnPart() {
        val a = Adapter("gemini")
        val r = request("gemini-3-flash")
        val g = a.payload(r).obj("generationConfig")!!.obj("thinkingConfig")!!
        assertEquals("HIGH", g.str("thinkingLevel")); assertFalse("thinkingBudget" in g)
        assertNotNull(a.payload(request("gemini-2.5-flash")).obj("generationConfig")!!.obj("thinkingConfig")!!["thinkingBudget"])
        val out = a.decode(sse(
            """{"candidates":[{"content":{"parts":[{"text":"review","thought":true},{"text":"start","thoughtSignature":"a"}]}}]}""",
            """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"sum","args":{"a":9}},"thoughtSignature":"b"},{"functionCall":{"name":"sum","args":{"a":2}},"thoughtSignature":"c"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":7,"candidatesTokenCount":8,"thoughtsTokenCount":3,"cachedContentTokenCount":1}}"""
        ), r)
        val next = a.payload(follow(r, out)).items("contents")
        assertEquals(listOf("a","b","c"), next[1].items("parts").mapNotNull { it.str("thoughtSignature") })
        assertEquals(2, next[2].items("parts").size)
        assertEquals(Reported(7, 11, 1, 3), out.usage())
        assertEquals("review", out.thinking())
    }

    @Test fun ollamaNdjsonAndLocalUsage() {
        val a = Adapter("ollama")
        val data = a.payload(request())
        assertEquals(8192L, data.obj("options")!!.count("num_ctx"))
        assertEquals("high", data.str("think"))
        val info = ollamaDetails("m", Json.parseToJsonElement("""{"capabilities":["vision","tools","thinking"],"thinking":{"values":[false,true]},"model_info":{"test.context_length":8192}}""").jsonObject)
        assertTrue(info.parameters!!.contains("think_boolean")); assertEquals(8192, info.context)
        val out = a.decode("""{"message":{"thinking":"T"},"done":false}
            |{"message":{"content":"A","tool_calls":[{"function":{"name":"sum","arguments":{"a":9}}}]},"done":false}
            |{"done":true,"prompt_eval_count":8,"eval_count":3,"eval_duration":1200000000}
        """.trimMargin())
        assertEquals("T", out.thinking()); assertEquals("A", out.text()); assertEquals("sum", out.calls().single().name)
        assertEquals(1_200_000_000L, out.usage().evalDurationNs)
        assertEquals("sum", a.payload(follow(request(), out)).items("messages").last().str("tool_name"))
    }
}
