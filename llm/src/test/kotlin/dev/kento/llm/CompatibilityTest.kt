package dev.kento.llm

import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class CompatibilityTest {
    private val q = LlmRequest("demo", listOf(Turn("system", "Rules"), Turn("user", "q")),
        params = GenParams(temperature = 0.5, output = 4096, effort = "high"))
    private fun events(a: Adapter, packet: String, request: LlmRequest = q) =
        buildList { a.stream(request, Buffer().writeUtf8(packet.trimIndent() + "\n"), ::add) }
    private fun String.obj() = Json.parseToJsonElement(this).jsonObject

    @Test fun normalizesKnownPathsAndForbidsOriginChanges() {
        assertEquals("https://host.test/v1", normalizeBaseUrl("https://host.test/v1/chat/completions/"))
        assertEquals("https://host.test/v1", normalizeBaseUrl("https://host.test"))
        assertEquals("https://host.test/v1beta", normalizeBaseUrl("https://host.test/", "gemini"))
        assertEquals("http://127.0.0.1:11434", normalizeBaseUrl("http://127.0.0.1:11434/api/chat", "ollama"))
        assertTrue(validBaseUrl("http://[::1]:1122/"))
        assertFalse(validBaseUrl("http://bad.test:1122/"))
        assertFalse(validBaseUrl("https://example.com/?api_key=secret"))
        assertFalse(validBaseUrl("https://abc@example.com"))
        for (path in listOf("https://bad.test", "//bad.test/x", "..", "x/../y", "x%2F..", "\\bad", "a?x", "x#foo"))
            assertThrows(IllegalArgumentException::class.java) { Compatibility(chatPath = path).validate() }
        val url = Adapter("gemini").target("https://host.test/v1beta", "//other.invalid/abc?key=nonce")
        assertEquals("host.test", url.host)
        assertEquals(setOf("alt"), url.queryParameterNames)
    }

    @Test fun manualOverridesAndSecretFreeExport() {
        val p = Compatibility(outputField = "max_completion_tokens", authHeader = "api-key",
            headers = mapOf("custom" to "private"), reasoningLevels = mapOf("high" to """{"level":3}""".obj()),
            streamOptions = false, omit = setOf("temperature"), extra = """{"top_k":10}""".obj(),
            models = mapOf("demo" to """{"chatPath":"custom/path","systemRole":"developer"}""".obj()))
        val decoded = Compatibility.fromJson(p.toJson())
        assertFalse(p.toJson().contains("private"))
        assertEquals(p.copy(headers = emptyMap()), decoded)
        val resolved = decoded.forModel(q.model)
        val manual = Learning.apply(resolved, listOf("output:max_tokens", "role:user"))
        assertEquals(resolved, manual)
        val a = Adapter("custom", manual)
        val payload = a.payload(q)
        assertFalse("temperature" in payload || "stream_options" in payload)
        assertEquals("developer", payload.items("messages").first().str("role"))
        assertEquals(4096L, payload.count("max_completion_tokens"))
        assertEquals("3", payload.str("level")); assertEquals("10", payload.str("top_k"))
        assertEquals("/api/custom/path", a.target("https://host.test/api", "demo").encodedPath)
        for (invalid in listOf(
            """{"model_url":"https://other.test"}""", """{"headers":{"x-custom":"abc"}}""",
            """{"extra":{"api_key":"abc"}}""", """{"extra":{"messages":[]}}""",
            """{"authHeader":"Host"}""", """{"models":{"demo":{"chatPath":"//bad"}}}""",
            """{"models":{"demo":{"models":{}}}}"""))
            assertTrue(invalid, runCatching { Compatibility.fromJson(invalid) }.isFailure)
    }

    @Test fun catalogueAliasesPricesAndNoPublishedData() {
        val root = """{"data":[{"id":"one","max_model_len":32768,"input_modalities":["text","image"],"max_output_tokens":7000,"effort":{"supported_levels":["low","high"]}},
          {"id":"other","max_context_length":8000,"capabilities":{"vision":false,"function_calling":true}},
          {"id":"missing"},{"id":"model","pricing":{"prompt":"0.0000001","completion":"0.000002"},"supported_parameters":["temperature","tools"],"top_provider":{"max_completion_tokens":200}},
          {"id":"one"}]}""".obj()
        val rows = Adapter("custom").models(root)
        assertEquals(4, rows.size)
        assertEquals(32768, rows.first().context); assertEquals(7000, rows.first().output)
        assertEquals(listOf("low","high"), rows.first().levels)
        assertEquals(true, rows.first().vision)
        assertEquals(false, rows[1].vision); assertEquals(true, rows[1].tools)
        assertNull(rows[2].vision); assertNull(rows[2].priceIn)
        assertEquals(.1, rows.last().priceIn!!, 1e-10); assertEquals(2.0, rows.last().priceOut!!, 1e-10)
        assertEquals("catalog", rows.last().sources["tools"]!!.source)
        val google = Adapter("gemini").models("""{"models":[{"name":"models/f","inputTokenLimit":32,"outputTokenLimit":10}]}""".obj()).single()
        assertEquals("f", google.id); assertEquals(32, google.context); assertEquals(10, google.output)
        assertThrows(ProtocolFailure::class.java) { Adapter("refuseless").models("""{"models":[]}""".obj()) }
    }

    @Test fun chineseCompletionsAndLegacyFunctionCall() {
        val qwen = Adapter("qwen").payload(q)
        assertEquals(true, qwen.bool("enable_thinking")); assertTrue(qwen.count("thinking_budget")!! > 0)
        val mini = Adapter("minimax").payload(q)
        assertFalse("temperature" in mini); assertTrue(mini.bool("reasoning_split")!!)
        assertTrue(Adapter("vllm").payload(q).obj("chat_template_kwargs")!!.bool("enable_thinking")!!)
        val out = events(Adapter("custom"), """
            {"choices":[{"delta":{"content":"<thi"}}]}
            {"choices":[{"delta":{"content":"nk>part 1"}}]}
            {"choices":[{"delta":{"content":" part 2</th"}}]}
            {"choices":[{"delta":{"content":"ink>ok","function_call":{"name":"sum","arguments":{"a":2}}}}]}
            {"usage":{"input_tokens":7,"output_tokens":3,"prompt_cache_hit_tokens":6},"choices":[{"delta":{},"finish_reason":"stop"}]}
        """)
        assertEquals("part 1 part 2", out.filterIsInstance<LlmEvent.Reasoning>().joinToString("") { it.value })
        assertEquals("ok", out.filterIsInstance<LlmEvent.Text>().single().value)
        assertEquals("""{"a":2}""", out.filterIsInstance<LlmEvent.Function>().single().call.arguments)
        assertEquals(6L, out.filterIsInstance<LlmEvent.Accounting>().single().value.cached)
    }

    @Test fun learningRequiresUnambiguousClientError() {
        val err = """{"detail":[{"loc":["body","top_k"],"type":"extra_forbidden"}]}"""
        val p = Compatibility()
        val rule = Learning.correction(422, err, p)
        assertEquals("omit:top_k", rule)
        assertNull(Learning.correction(500, err, p)); assertNull(Learning.correction(400,"some failure",p))
        assertNull(Learning.classify("invalid tool_choice while tools supported"))
        assertEquals("unsupported_tools", Learning.classify("This model does not support tools"))
        assertEquals("no_channel", Learning.classify("当前分组下对于模型无可用渠道"))
        assertEquals("stream_options:off", Learning.correction(400,"不支持 stream_options",p))
        assertEquals("replay:always", Learning.correction(400,"reasoning_content is required",p))
        assertEquals("output:max_completion_tokens", Learning.correction(400,
            """{"error":{"message":"unsupported parameter, use max_completion_tokens","param":"max_tokens"}}""",p))
    }

    @Test fun textToolsRequireExactWrapperAndKnownName() {
        val schema = """[{"type":"function","function":{"name":"sum","parameters":{}}}]"""
        val r = q.copy(tools = Json.parseToJsonElement(schema).jsonArray)
        val a = Adapter("custom", Compatibility(toolMode = "text"))
        fun parse(value: String): List<LlmEvent> {
            val packet = buildJsonObject { putJsonArray("choices") { add(buildJsonObject {
                putJsonObject("delta") { put("content", value) }
                put("finish_reason", "stop")
            }) } }
            return events(a, packet.toString(), r)
        }
        val call = """<tool_call>{"name":"sum","arguments":{"a":1}}</tool_call>"""
        assertTrue(parse(call).filterIsInstance<LlmEvent.Function>().single().call.textMode)
        for (invalid in listOf("Mention: $call", "$call$call", call.replace("sum","other")))
            assertTrue(parse(invalid).none { it is LlmEvent.Function })
        assertFalse("tools" in a.payload(r))
    }

    @Test fun nonUsdBalancesAndProviderMoney() {
        val ds = Adapter("deepseek").balance("""{"balance_infos":[{"currency":"CNY","total_balance":"2.15"}]}""".obj())
        assertEquals(Credit(2.15, "CNY"), ds)
        val router = Adapter("openrouter")
        assertEquals(Credit(5.0,"USD",0.2),router.balance("""{"data":{"limit_remaining":5,"usage":0.2}}""".obj()))
        val out = events(router, """data: {"usage":{"prompt_tokens":3,"completion_tokens":9,"cost":0.001},"choices":[{"delta":{"content":"A"},"finish_reason":"stop"}]}""")
        assertEquals(0.001, out.filterIsInstance<LlmEvent.Accounting>().single().value.charged!!, 1e-7)
        assertEquals("anthropic", declaredProtocol("""{"id":"claude-3","supported_endpoint":["anthropic"]}""".obj()))
        assertNull(declaredProtocol("""{"id":"claude-3"}""".obj()))
        val rate = GatewayPrice(1.2, 2.0, .5, "credits")
        assertEquals(12.0, rate.cost(10,5), 1e-8)
    }
}
