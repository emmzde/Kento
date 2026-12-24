package dev.kento.llm

import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class RoundTripContractTest {
    private val schema = Json.parseToJsonElement("""[{"type":"function","function":{"name":"echo",
        "description":"Echo a string","parameters":{"type":"object","properties":{"word":{"type":"string"}}}}}]""").jsonArray
    private val start = LlmRequest("fixture", listOf(Turn("system", "test"), Turn("user", "question")), schema, "echo")
    private val responses = mapOf(
        "chat" to """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"echo","arguments":"{\"word\":\"x\"}"}}]},"finish_reason":"tool_calls"}]}""",
        "responses" to """{"type":"response.completed","response":{"output":[{"type":"function_call","name":"echo","call_id":"a","arguments":"{\"word\":\"x\"}"}]}}""",
        "anthropic" to """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","name":"echo","id":"a","input":{"word":"x"}}}
            |{"type":"content_block_stop","index":0}
            |{"type":"message_stop"}""".trimMargin(),
        "gemini" to """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"echo","args":{"word":"x"}}}]},"finishReason":"STOP"}]}""",
        "ollama" to """{"message":{"tool_calls":[{"function":{"name":"echo","arguments":{"word":"x"}}}]},"done":true}"""
    )

    private fun Adapter.decode(body: String, request: LlmRequest = start): List<LlmEvent> =
        buildList { stream(request, Buffer().writeUtf8(body.trimIndent() + "\n"), ::add) }

    @Test fun nativeLevelsHaveProvenanceAndDoNotLeakToUnknownHosts() {
        fun levels(provider: String, model: String): ModelInfo = Adapter(provider).models(
            Json.parseToJsonElement("""{"data":[{"id":"$model"}]}""")).single()
        assertTrue("off" !in levels("openai", "gpt-6.3-astra").levels)
        assertTrue("max" in levels("openai", "gpt-6.3-astra").levels)
        assertEquals("adapter", levels("anthropic", "claude-opus-4-7").sources["reasoning"]?.source)
        assertTrue("xhigh" !in levels("anthropic", "claude-sonnet-4-6").levels)
        assertTrue("off" !in levels("gemini", "gemini-2.5-pro").levels)
        assertTrue("off" in levels("gemini", "gemini-2.5-flash").levels)
        assertTrue(levels("custom", "claude-sonnet-4-6").levels.isEmpty())
        assertTrue(levels("openai", "unknown").levels.isEmpty())
        val explicit = Adapter("openai").models(Json.parseToJsonElement(
            """{"data":[{"id":"gpt-5.2","reasoning_efforts":["low"]}]}""")).single()
        assertEquals(listOf("low"), explicit.levels)
        assertEquals("catalog", explicit.sources["reasoning"]?.source)
    }

    @Test fun twoConsecutiveToolRoundsOnEveryProtocol() {
        for ((protocol, reply) in responses) {
            val a = Adapter("custom", Compatibility(protocol = protocol))
            var request = start
            repeat(2) { number ->
                val body = a.payload(request)
                assertTrue(protocol, "echo" in body.toString())
                val events = a.decode(reply, request)
                val call = events.filterIsInstance<LlmEvent.Function>().single().call
                assertEquals(protocol, "echo", call.name)
                assertEquals(protocol, """{"word":"x"}""", call.arguments)
                assertTrue(protocol, events.last() is LlmEvent.End)
                request = request.copy(turns = request.turns + Turn("assistant", "", calls = listOf(call)) +
                    Turn("tool", "result-$number", callId = call.id))
            }
            val encoded = a.payload(request.copy(toolChoice = "none")).toString()
            assertTrue(protocol, "result-0" in encoded && "result-1" in encoded)
        }
    }

    @Test fun malformedAndErrorFramesAreNotSuccessfulAnswers() {
        for (provider in listOf("refuseless", "openrouter", "groq", "mistral", "deepseek",
            "anthropic", "openai", "gemini", "ollama", "custom")) {
            val a = Adapter(provider)
            for ((input, expected) in listOf(
                "data: {\"error\":{\"code\":\"model_busy\",\"message\":\"busy\"}}\n\n" to "model_busy",
                ": ping\n\n" to "cut", "<!DOCTYPE html>" to "html", "data: bad\n\n" to "malformed")) {
                val failure = assertThrows(ProtocolFailure::class.java) { a.decode(input) }
                assertEquals(provider, expected, failure.code)
            }
        }
        val gemini = Adapter("gemini")
        assertEquals("filtered", assertThrows(ProtocolFailure::class.java) {
            gemini.decode("""{"promptFeedback":{"blockReason":"SAFETY"}}""")
        }.code)
        assertEquals("length", assertThrows(ProtocolFailure::class.java) {
            Adapter("openai").decode("""{"type":"response.incomplete"}""")
        }.code)
    }

    @Test fun nonStreamingRepliesAndManualUsageMappings() {
        val p = Compatibility(stream = false, reasoningField = "scratch",
            usageFields = mapOf("input" to "account.in", "output" to "account.out", "cached" to "account.hits",
                "cost" to "account.billed"), currency = "USD")
        val reply = """
            {
                "choices": [{"message":{"scratch":"brief","content":"complete"}}],
                "account":{"in":12,"out":8,"hits":7,"billed":"0.04"}
            }
        """
        val out = Adapter("custom", p).decode(reply)
        assertEquals("complete", out.filterIsInstance<LlmEvent.Text>().single().value)
        assertEquals("brief", out.filterIsInstance<LlmEvent.Reasoning>().single().value)
        assertEquals(Reported(12, 8, 7, 0, 0.04), out.filterIsInstance<LlmEvent.Accounting>().single().value)
        val unknown = Adapter("custom", p.copy(currency = "CNY")).decode(reply)
        assertNull(unknown.filterIsInstance<LlmEvent.Accounting>().single().value.charged)
    }

    @Test fun oneCorrectionKeepsMostRecentImagesAndCannotChangeAManualLimit() {
        val clue = Learning.correction(400, "Only 2 images per request", Compatibility())!!
        val manual = Compatibility(maxImages = 1)
        assertEquals(manual, Learning.apply(manual, listOf(clue)))
        val learned = Learning.apply(Compatibility(), listOf(clue))
        val request = start.copy(turns = listOf(Turn("user", "old", listOf("old-image")),
            Turn("user", "new", listOf("new-one", "new-two"))))
        val payload = Adapter("custom", learned).payload(request).toString()
        assertTrue("old-image" !in payload && "new-one" in payload && "new-two" in payload)
        assertNull(Learning.correction(400, "Only 2 images per request", Compatibility(autoTune = false)))
    }

    @Test fun nativeConnectionsKeepReadTimeoutWithoutAcceptingWireFormatOverrides() {
        val p = Compatibility(timeoutSeconds = 10, protocol = "gemini", stream = false, chatPath = "another")
        for (name in listOf("refuseless", "openai", "anthropic", "openrouter", "deepseek", "ollama", "gemini",
            "groq", "mistral", "openuncensored")) {
            val actual = Adapter(name, p)
            assertEquals(10, actual.profile.timeoutSeconds)
            assertTrue(actual.profile.stream)
            assertEquals("", actual.profile.chatPath)
            assertEquals(Adapter(name).protocol, actual.protocol)
            assertThrows(IllegalArgumentException::class.java) { Adapter(name, p.copy(timeoutSeconds = 0)) }
        }
    }

    @Test fun additionalHeadersCannotRewriteTheHostEvenForNativeProtocols() {
        for (provider in listOf("openai", "custom", "anthropic", "ollama")) {
            assertThrows(IllegalArgumentException::class.java) {
                Adapter(provider, Compatibility(headers = mapOf("hOsT" to "other.invalid")))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            Compatibility.fromJson("""{"pricingPath":"//other.invalid/catalog"}""")
        }
    }
}
