package dev.kento.data.net

import dev.kento.data.settings.Settings
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Acceptance rows 1, 3, 4, 6, 7, 8 and 67. No credential or real provider traffic. */
class LocalProviderJourneyTest {
    private val schema = Json.parseToJsonElement("""[{"type":"function","function":{"name":"echo","description":"Echo",
        "parameters":{"type":"object","properties":{"word":{"type":"string"}},"required":["word"]}}}]""").jsonArray

    private fun sse(vararg packets: String) = packets.joinToString("\n\n", postfix = "\n\n") { "data: $it" }
    private fun tool(provider: String): String = when (provider) {
        "openai" -> sse(
            """{"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"r","encrypted_content":"SIGNED","summary":[]}}""",
            """{"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","call_id":"a","name":"echo","arguments":""}}""",
            """{"type":"response.function_call_arguments.delta","output_index":1,"delta":"{\"word\":\"test\"}"}""",
            """{"type":"response.completed","response":{"usage":{"input_tokens":10,"output_tokens":3}}}""")
        "anthropic" -> sse(
            """{"type":"message_start","message":{"usage":{"input_tokens":10}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"x","signature":"SIGNED"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"a","name":"echo","input":{"word":"test"}}}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"message_delta","usage":{"output_tokens":3}}""",
            """{"type":"message_stop"}""")
        "gemini" -> sse("""{"candidates":[{"content":{"parts":[{"functionCall":{"name":"echo","args":{"word":"test"}},"thoughtSignature":"SIGNED"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":3}}""")
        "ollama" -> """{"message":{"role":"assistant","thinking":"SIGNED","tool_calls":[{"function":{"name":"echo","arguments":{"word":"test"}}}]},"done":true,"prompt_eval_count":10,"eval_count":3}""" + "\n"
        else -> {
            val hint = if (provider == "openrouter") """"reasoning_details":[{"type":"reasoning.encrypted","data":"SIGNED"}]"""
                else """"reasoning_content":"SIGNED""""
            sse("""{"choices":[{"delta":{$hint,"tool_calls":[{"index":0,"id":"a","function":{"name":"echo","arguments":"{\"word\":\"test\"}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":3}}""","[DONE]")
        }
    }

    private fun answer(provider: String): String = when (provider) {
        "openai" -> sse("""{"type":"response.output_text.delta","delta":"KENTO"}""",
            """{"type":"response.completed","response":{"usage":{"input_tokens":20,"output_tokens":4}}}""")
        "anthropic" -> sse("""{"type":"message_start","message":{"usage":{"input_tokens":20}}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"KENTO"}}""",
            """{"type":"message_delta","usage":{"output_tokens":4}}""", """{"type":"message_stop"}""")
        "gemini" -> sse("""{"candidates":[{"content":{"parts":[{"text":"KENTO"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":20,"candidatesTokenCount":4}}""")
        "ollama" -> """{"message":{"role":"assistant","content":"KENTO"},"done":true,"prompt_eval_count":20,"eval_count":4}""" + "\n"
        else -> sse("""{"choices":[{"delta":{"content":"KENTO"},"finish_reason":"stop"}],"usage":{"prompt_tokens":20,"completion_tokens":4}}""", "[DONE]")
    }

    private fun run(provider: String) {
        val meter = UsageMeter()
        runBlocking(meter) {
            MockWebServer().use { server ->
                val google = provider == "gemini"
                val local = provider == "ollama"
                val prefix = when { google -> "/v1beta"; local -> "/"; else -> "/v1" }
                val settings = Settings(id = "journey-$provider", model = "demo", provider = provider,
                    baseUrl = server.url(prefix).toString(), apiKey = if (local) "" else "local-fixture")
                val catalog = when (provider) {
                    "gemini" -> """{"models":[{"name":"models/demo","supportedGenerationMethods":["generateContent"],"inputTokenLimit":8192}]}"""
                    "ollama" -> """{"models":[{"name":"demo","model":"demo"}]}"""
                    "openrouter" -> """{"data":[{"id":"demo","context_length":8192,"supported_parameters":["tools","reasoning"],"reasoning":{"supported_efforts":["high","low","none"],"mandatory":true}}]}"""
                    "mistral" -> """{"data":[{"id":"demo","capabilities":{"function_calling":true},"max_context_length":8192}]}"""
                    else -> """{"data":[{"id":"demo","context_length":8192}]}"""
                }
                server.enqueue(MockResponse().setBody(catalog))
                if (local) server.enqueue(MockResponse().setBody("""{"capabilities":["tools"],"model_info":{"demo.context_length":8192}}"""))
                val api = Provider(backoff = emptyList())
                val s = settings.copy(catalog = api.models(settings))
                assertEquals(8192, s.option()?.contextLength)
                if (provider == "openrouter") assertEquals(listOf("low","high"), s.levels())
                val models = server.takeRequest()
                assertEquals("GET", models.method)
                assertEquals(if (local) "/api/tags" else "$prefix/models", models.path)
                if (local) assertEquals("/api/show", server.takeRequest().path)
                server.enqueue(MockResponse().setBody(tool(provider)))
                server.enqueue(MockResponse().setBody(answer(provider)))
                val input = listOf(Turn("user", "question"))
                val first = api.stream(s, input, schema, toolChoice = "echo", chat = true).toList()
                val call = first.mapNotNull { it.tool }.single()
                assertEquals("echo", call.name)
                assertEquals("""{"word":"test"}""", call.arguments)
                val assistant = Turn("assistant", "", calls = listOf(call),
                    reasoning = first.filter { it.thinking }.joinToString("") { it.text })
                val result = Turn("tool", "TOOL-RESULT", callId = call.id)
                val second = api.stream(s, input + assistant + result, schema, toolChoice = "none", chat = true).toList()
                assertEquals("KENTO", second.joinToString("") { it.text })
                val firstRequest = server.takeRequest()
                val secondRequest = server.takeRequest()
                val endpoint = when (provider) {
                    "openai" -> "/v1/responses"
                    "anthropic" -> "/v1/messages"
                    "gemini" -> "/v1beta/models/demo:streamGenerateContent?alt=sse"
                    "ollama" -> "/api/chat"
                    else -> "/v1/chat/completions"
                }
                for (request in listOf(firstRequest, secondRequest)) {
                    assertEquals("POST", request.method)
                    assertEquals(endpoint, request.path)
                    when (provider) {
                        "anthropic" -> assertEquals("local-fixture", request.getHeader("x-api-key"))
                        "gemini" -> assertEquals("local-fixture", request.getHeader("x-goog-api-key"))
                        "ollama" -> assertNull(request.getHeader("Authorization"))
                        else -> assertEquals("Bearer local-fixture", request.getHeader("Authorization"))
                    }
                }
                assertTrue("echo" in firstRequest.body.readUtf8())
                val body = secondRequest.body.readUtf8()
                assertTrue("TOOL-RESULT" in body)
                if (provider !in setOf("groq", "mistral")) assertTrue("SIGNED" in body)
                assertEquals(2, meter.value.requests)
                assertEquals(30L, meter.value.input)
                assertEquals(7L, meter.value.output)
                assertEquals(0, meter.value.guessed)
                assertEquals(if (local) 4 else 3, server.requestCount)
            }
        }
    }
    @After fun clear() = RequestHistory.resetAll()
    @Test fun openAiResponses() = run("openai")
    @Test fun anthropicMessages() = run("anthropic")
    @Test fun googleGemini() = run("gemini")
    @Test fun ollamaLocal() = run("ollama")
    @Test fun openRouter() = run("openrouter")
    @Test fun deepSeek() = run("deepseek")
    @Test fun mistral() = run("mistral")
    @Test fun groq() = run("groq")
    @Test fun refuseless() = run("refuseless")
}
