package dev.kento.data.net

import dev.kento.data.settings.Settings
import dev.kento.llm.Compatibility
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Synthetic protocol matrix. Each row starts from a blank runtime profile and a tiny public catalogue. */
class CompatibilityMatrixTest {
    private data class Case(
        val name: String, val style: String, val parameter: String, val refusal: String = "",
        val manual: Compatibility = Compatibility(), val legacy: Boolean = false, val tags: Boolean = false
    )

    private fun packet(delta: String) = MockResponse().setBody(
        "data: {\"choices\":[{\"delta\":$delta,\"finish_reason\":\"stop\"}]," +
            "\"usage\":{\"prompt_tokens\":35,\"completion_tokens\":6,\"prompt_cache_hit_tokens\":5}}\n\ndata: [DONE]\n\n")
    private fun answer(row: Case) = packet(if (row.tags) """{"content":"<think>proof</think>KENTO"}"""
        else """{"reasoning_content":"proof","content":"KENTO"}""")
    private fun tools(row: Case, round: Int = 1): MockResponse {
        val fn = """{"name":"echo_probe","arguments":{"word":"KENTO"}}"""
        return packet(if (row.legacy) """{"function_call":$fn}""" else
            """{"reasoning_content":"proof","tool_calls":[{"index":0,"id":"tc$round","function":$fn}]}""")
    }


    private val schema = Json.parseToJsonElement("""[{"type":"function","function":{"name":"echo_probe",
        "parameters":{"type":"object","properties":{"word":{"type":"string"}}}}}]""").jsonArray

    private suspend fun verifyTwoRounds(api: Provider, host: MockWebServer, s: Settings, row: Case) {
        val before = host.requestCount
        val turns = mutableListOf(Turn("user", "test"))
        repeat(3) { step ->
            host.enqueue(if (step < 2) tools(row, step + 1) else answer(row))
            val out = api.stream(s, turns, schema, toolChoice = if (step == 2) "none" else "echo_probe",
                chat = true).toList()
            val request = Json.parseToJsonElement(host.takeRequest().body.readUtf8()).jsonObject
            val history = request.getValue("messages").jsonArray
            assertEquals(1 + 2 * step, history.size)
            if (step > 0) {
                assertEquals(if (row.legacy) "function" else "tool", history.last().jsonObject.str("role"))
                assertEquals("result-$step", history.last().jsonObject.str("content"))
                if (row.legacy) assertTrue("function_call" in history[history.size - 2].jsonObject)
                else assertEquals("proof", history[history.size - 2].jsonObject.str("reasoning_content"))
            }
            assertEquals(35L, out.mapNotNull { it.usage }.last().input)
            val reasoning = out.filter { it.thinking }.joinToString("") { it.text }
            if (step < 2) {
                val tool = out.mapNotNull { it.tool }.single()
                assertEquals("echo_probe", tool.name)
                assertEquals("KENTO", Json.parseToJsonElement(tool.arguments).jsonObject.str("word"))
                turns += Turn("assistant", "", calls = listOf(tool), reasoning = reasoning)
                turns += Turn("tool", "result-" + (step + 1), callId = tool.id)
            } else {
                assertEquals("KENTO", out.filterNot { it.thinking }.joinToString("") { it.text })
                assertEquals("proof", reasoning)
            }
        }
        assertEquals(row.name, 3, host.requestCount - before)
    }

    @Test fun missingRequiredReasoningIsCorrectedOnceThenRememberedOnTheSameModel() = runBlocking {
        val api = Provider(backoff = emptyList())
        val row = Case("deepseek", "thinking", "thinking")
        MockWebServer().use { host ->
            val s = Settings(id = "requires-replay", apiKey = "fixture", provider = "custom",
                model = "same-model", baseUrl = host.url("/v1").toString())
            val turns = listOf(Turn("user", "first"), Turn("assistant", "text", reasoning = "previous"),
                Turn("user", "next"))
            host.enqueue(MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"reasoning_content is required"}}"""))
            host.enqueue(answer(row))
            host.enqueue(answer(row))
            repeat(2) { api.stream(s, turns, schema, chat = true).toList() }
            assertEquals(3, host.requestCount)
            assertFalse("previous" in host.takeRequest().body.readUtf8())
            repeat(2) { assertTrue("previous" in host.takeRequest().body.readUtf8()) }
            assertEquals("always", RequestHistory.effective(s).replay)
            assertEquals("auto", RequestHistory.effective(s.copy(model = "other")).replay)
        }
    }

    @After fun cleanup() = RequestHistory.resetAll()

    @Test fun documentedDialectsAreLearnedAndStillWorkWithFullyManualProfiles() = runBlocking {
        val matrix = listOf(
            Case("qwen", "enable_thinking", "enable_thinking"),
            Case("minimax", "thinking", "thinking", manual = Compatibility(reasoningField = "reasoning_content")),
            Case("deepseek", "thinking", "thinking", manual = Compatibility(replay = "always")),
            Case("vllm", "template", "chat_template_kwargs",
                """{"detail":[{"loc":["body","stream_options"],"type":"extra_forbidden"}]}""",
                Compatibility(streamOptions = false)),
            Case("llama.cpp", "template", "chat_template_kwargs", tags = true),
            Case("legacy", "effort", "reasoning_effort", manual = Compatibility(toolChoice = "legacy"), legacy = true),
            Case("regional", "thinking", "thinking", """{"error":{"message":"不支持 stream_options"}}""",
                Compatibility(streamOptions = false))
        )
        val api = Provider(backoff = emptyList())
        matrix.forEach { row ->
            MockWebServer().use { host ->
                val initial = Settings(id = "matrix-" + row.name, apiKey = "fake-fixture", provider = "custom",
                    model = "fixture", baseUrl = host.url("/v1").toString())
                val start = System.nanoTime()
                val param = row.parameter
                host.enqueue(MockResponse().setBody("""{"data":[{"id":"fixture","max_model_len":8192,
                    "reasoning_efforts":["off","high"],"supported_parameters":["tools","$param"],
                    "pricing":{"input_per_m":1.0,"output_per_m":2.0}}]}"""))
                val s = initial.copy(catalog = api.models(initial))
                assertEquals(8192, s.option()?.contextLength)
                assertEquals("/v1/models", host.takeRequest().path)
                if (row.refusal.isNotEmpty()) host.enqueue(MockResponse()
                    .setResponseCode(if (row.name == "vllm") 422 else 400).setBody(row.refusal))
                host.enqueue(answer(row))
                host.enqueue(tools(row))
                host.enqueue(answer(row))
                host.enqueue(answer(row))
                val report = api.probe(s)
                val elapsed = (System.nanoTime() - start) / 1_000_000
                val calls = if (row.refusal.isEmpty()) 4 else 5
                assertEquals(row.name, calls + 1, host.requestCount)
                assertTrue(row.name + report, "0.000188" in report)
                assertEquals(row.name, row.style, RequestHistory.effective(s).reasoning)
                if (row.refusal.isNotEmpty()) {
                    assertTrue("stream_options" in host.takeRequest().body.readUtf8())
                    assertEquals(false, RequestHistory.effective(s).streamOptions)
                }
                repeat(4) { index ->
                    val body = Json.parseToJsonElement(host.takeRequest().body.readUtf8()).jsonObject
                    assertTrue(row.name + ": " + body, param in body)
                    if (row.refusal.isNotEmpty()) assertFalse("stream_options" in body)
                    if (index == 2) {
                        val messages = body.getValue("messages").jsonArray
                        val role = messages.last().jsonObject.str("role")
                        assertEquals(if (row.legacy) "function" else "tool", role)
                        if (row.legacy) assertTrue("function_call" in messages[1].jsonObject)
                        else assertEquals("proof", messages[1].jsonObject.str("reasoning_content"))
                    }
                }
                val turns = mutableListOf<Turn>()
                repeat(20) { number ->
                    host.enqueue(answer(row))
                    turns += Turn("user", "turn $number")
                    val out = api.stream(s, turns, chat = true).toList()
                    val content = out.filterNot { it.thinking }.joinToString("") { it.text }
                    assertEquals("KENTO", content)
                    assertEquals("proof", out.filter { it.thinking }.joinToString("") { it.text })
                    assertEquals(35L, out.last().usage!!.input)
                    turns += Turn("assistant", content)
                    val sent = Json.parseToJsonElement(host.takeRequest().body.readUtf8()).jsonObject
                    if (row.refusal.isNotEmpty()) assertFalse("stream_options" in sent)
                }
                assertEquals(row.name, 21 + calls, host.requestCount)
                verifyTwoRounds(api, host, s, row)
                RequestHistory.reset(s)
                val manual = row.manual.copy(reasoning = row.style, autoTune = false)
                val restored = s.copy(compatibility = Compatibility.fromJson(manual.toJson()))
                host.enqueue(answer(row))
                api.stream(restored, turns, chat = true).toList()
                val sent = Json.parseToJsonElement(host.takeRequest().body.readUtf8()).jsonObject
                assertTrue(param in sent)
                if (row.refusal.isNotEmpty()) assertFalse("stream_options" in sent)
                verifyTwoRounds(api, host, restored, row)
                assertTrue(RequestHistory.learned(restored).isEmpty())
                println("matrix " + row.name + ": probes=$calls; fixtureUSD=0.000188; elapsedMs=$elapsed; retriesAfterSetup=0")
            }
        }
    }
}
