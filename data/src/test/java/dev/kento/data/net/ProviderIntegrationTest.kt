package dev.kento.data.net

import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.Settings
import dev.kento.llm.Adapter
import dev.kento.llm.Compatibility
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** All requests in this suite go to a local mock. No API keys, quotas or external network. */
class ProviderIntegrationTest {
    private val api = Provider(backoff = emptyList())
    private val chat = listOf(Turn("user", "test"))
    private fun MockWebServer.settings(id: String = "provider-it", provider: String = "custom") =
        Settings(id = id, provider = provider, model = "demo", baseUrl = url("/v1").toString(), apiKey = "test-$id")
    private fun answer(text: String = "ok") = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"$text\"}}]}\n\ndata: [DONE]\n\n")
    private fun reject(status: Int, detail: String) = MockResponse().setResponseCode(status).setBody(detail)
    @After fun clear() = RequestHistory.resetAll()

    @Test fun openRouterFieldsMatchPublicCatalogueAndChargeOverridesTheEstimate() {
        // Redacted to relevant fields from a public, unauthenticated GET /api/v1/models on 2026-12-13.
        val raw = Json.parseToJsonElement("""
            {"data":[{"id":"openai/gpt-6.3-astra","context_length":1050000,
             "top_provider":{"max_completion_tokens":128000},"supported_parameters":["reasoning","tools"],
             "architecture":{"input_modalities":["file","image","text","audio"]},
             "pricing":{"prompt":"0.000008","completion":"0.00004","input_cache_read":"0.0000004",
               "input_cache_write":"0.00001","overrides":[{"min_prompt_tokens":272000,
               "prompt":"0.000016","completion":"0.00006","input_cache_read":"0.0000008","input_cache_write":"0.00002"}]}}]}""")
        val option = Adapter("openrouter").models(raw).single().option("openrouter")
        assertEquals(1050000, option.contextLength)
        assertEquals(128000, option.maxOutput)
        assertTrue(option.tools == true && option.pdf == true && option.vision == true)
        assertEquals(8.0, option.priceIn!!, 1e-9)
        assertEquals(40.0, option.priceOut!!, 1e-9)
        assertEquals(0.4, option.priceCached!!, 1e-9)
        val short = priced(Reported(100, 8, 5, 2, cacheWrite = 20), option, 0, 0)
        assertEquals((75 * 8.0 + 5 * 0.4 + 20 * 10.0 + 8 * 40.0) / 1e6, short.cost, 1e-9)
        val long = priced(Reported(272000, 10, 40, 0, cacheWrite = 30), option, 0, 0)
        assertEquals((271930 * 16.0 + 40 * 0.8 + 30 * 20.0 + 10 * 60.0) / 1e6, long.cost, 1e-9)
        val charged = priced(Reported(272000, 10, 40, 0, charged = 0.72), option, 0, 0)
        assertEquals(0.72, charged.cost, 1e-9)
        assertTrue(charged.precise)
    }

    @Test fun correctionIsScopedManualWinsAndNextTwentyTurnsNeedNoRetry() = runBlocking {
        MockWebServer().use { server ->
            val s = server.settings()
            server.enqueue(reject(422, """{"detail":[{"loc":["body","stream_options"],"type":"extra_forbidden"}]}"""))
            repeat(21) { server.enqueue(answer()) }
            repeat(21) { assertEquals("ok", api.stream(s, chat).toList().joinToString("") { it.text }) }
            assertEquals(22, server.requestCount)
            assertTrue("stream_options" in Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject)
            repeat(21) { assertFalse("stream_options" in Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject) }
            assertTrue("stream_options:off" in RequestHistory.learned(s))
            assertNull(RequestHistory.effective(s.copy(model = "other")).streamOptions)
            assertNull(RequestHistory.effective(s.copy(id = "other")).streamOptions)
            assertNull(RequestHistory.effective(s.copy(baseUrl = s.baseUrl + "/other")).streamOptions)
            assertTrue(RequestHistory.effective(s.copy(compatibility = Compatibility(streamOptions = true))).streamOptions == true)
            RequestHistory.reset(s)
            assertEquals("", RequestHistory.learned(s))
        }
    }

    @Test fun correctionGetsOneRetryAndIsNotSavedIfTheRetryFails() = runBlocking {
        MockWebServer().use { server ->
            val s = server.settings()
            repeat(2) { server.enqueue(reject(400, """{"error":{"param":"max_tokens","message":"unsupported"}}""")) }
            assertTrue(runCatching { api.stream(s, chat, maxTokens = 20).toList() }.isFailure)
            assertEquals(2, server.requestCount)
            assertTrue("max_tokens" in server.takeRequest().body.readUtf8())
            assertTrue("max_completion_tokens" in server.takeRequest().body.readUtf8())
            assertEquals("", RequestHistory.learned(s))
        }
    }

    @Test fun fallbacksHaveIndependentCredentialsAndNeverReceiveReasoningOrPartialTurns() = runBlocking {
        MockWebServer().use { primary ->
            MockWebServer().use { reserve ->
                val alt = reserve.settings("alternate").copy(compatibility = Compatibility(replay = "always"))
                val s = primary.settings().copy(fallbacks = listOf(alt))
                primary.enqueue(reject(503, "overloaded"))
                reserve.enqueue(answer("fallback"))
                val history = listOf(Turn("user", "one"), Turn("assistant", "answer", reasoning = "private-data",
                    replay = """{"protocol":"chat","model":"demo","blocks":[{"reasoning_content":"opaque-data"}]}"""),
                    Turn("user", "new"))
                assertEquals("fallback", api.stream(s, history).toList().single().text)
                assertEquals("Bearer test-provider-it", primary.takeRequest().getHeader("Authorization"))
                val actual = reserve.takeRequest()
                assertEquals("Bearer test-alternate", actual.getHeader("Authorization"))
                val text = actual.body.readUtf8()
                assertTrue("answer" in text && "private-data" !in text && "opaque-data" !in text)
                // The first fragment of an incomplete tool call has arrived, even though no text was shown yet.
                primary.enqueue(MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"a\"}]}}]}\n\n"))
                reserve.enqueue(answer("must not run"))
                assertTrue(runCatching { api.stream(s, chat).toList() }.isFailure)
                assertEquals(2, primary.requestCount)
                assertEquals(1, reserve.requestCount)
            }
        }
    }

    @Test fun redirectCannotMoveAKeyAndRestoredConnectionsAreOfflineUntilApproved() = runBlocking {
        MockWebServer().use { host ->
            MockWebServer().use { other ->
                val s = host.settings(provider = "deepseek")
                host.enqueue(MockResponse().setResponseCode(307).setHeader("Location", other.url("/other")))
                other.enqueue(answer())
                assertTrue(runCatching { api.stream(s, chat).toList() }.isFailure)
                assertEquals(1, host.requestCount)
                assertEquals(0, other.requestCount)
                val restored = s.copy(needsReview = true, fallbacks = listOf(other.settings("other")))
                assertNull(api.probeEstimate(restored))
                assertNull(api.balances.text(restored))
                assertEquals("needs_review", (runCatching { api.models(restored) }.exceptionOrNull() as ProviderIssue).code)
                assertEquals("needs_review", (runCatching { api.stream(restored, chat).toList() }.exceptionOrNull() as ProviderIssue).code)
                assertEquals(1, host.requestCount)
                assertEquals(0, other.requestCount)
            }
        }
    }

    @Test fun journalRequiresOptInAndMasksEveryConfiguredConnection() = runBlocking {
        MockWebServer().use { server ->
            val s = server.settings().copy(allSecrets = listOf("secret-elsewhere", "secret-proxy"))
            server.enqueue(answer())
            api.stream(s, chat).toList()
            assertEquals("", RequestHistory.read(s.id))
            server.enqueue(answer("reply secret-elsewhere secret-proxy"))
            api.stream(s.copy(logRequests = true), listOf(Turn("user", "hello test-provider-it"))).toList()
            val log = RequestHistory.read(s.id)
            assertTrue("hello" in log && "reply" in log)
            assertFalse("test-provider-it" in log || "secret-elsewhere" in log || "secret-proxy" in log)
            RequestHistory.clear(s.id)
            assertEquals("", RequestHistory.read(s.id))
        }
    }

    @Test fun nativeHeadersBalanceAndOrdinaryCustomFieldsUseTheirOwnOrigin() = runBlocking {
        MockWebServer().use { server ->
            for ((type, auth) in listOf("anthropic" to "x-api-key", "gemini" to "x-goog-api-key", "custom" to "X-My-Token")) {
                val original = server.settings(provider = type)
                val s = if (type == "custom") original.copy(compatibility = Compatibility(authHeader = auth)) else original
                server.enqueue(MockResponse().setBody("""{"data":[{"id":"demo"}]}"""))
                assertEquals("demo", api.models(s).single().id)
                val sent = server.takeRequest()
                assertEquals(s.apiKey, sent.getHeader(auth))
                assertNull(sent.getHeader("Authorization"))
                if (type == "anthropic") assertEquals("2023-06-01", sent.getHeader("anthropic-version"))
            }
            server.enqueue(MockResponse().setBody("""{"balance_infos":[{"currency":"CNY","total_balance":"14.55"}]}"""))
            assertEquals(Balance(14.55, "CNY"), api.balances.text(server.settings(provider = "deepseek")))
            assertEquals("/user/balance", server.takeRequest().path)
            server.enqueue(MockResponse().setBody("""{"data":{"limit_remaining":8,"usage":2}}"""))
            assertEquals(Balance(8.0, "USD", 2.0), api.balances.text(server.settings(provider = "openrouter")))
            assertEquals("/v1/key", server.takeRequest().path)
        }
    }

    @Test fun noProbeWithoutAValidEstimateAndOnlySyntheticDataInConfirmedProbes() = runBlocking {
        MockWebServer().use { server ->
            val unknown = server.settings().copy(systemPrompt = "PRIVATE-PERSONA", logRequests = true)
            assertNull(api.probeEstimate(unknown))
            assertTrue(runCatching { api.probe(unknown) }.isFailure)
            val costly = unknown.copy(catalog = listOf(ModelOption("demo", priceIn = 1.0, priceOut = 50.0)))
            assertNull(api.probeEstimate(costly))
            assertEquals(0, server.requestCount)
            val local = unknown.copy(catalog = listOf(ModelOption("demo", priceIn = 1.0, priceOut = 2.0, tools = false)))
            assertEquals(0.008, api.probeEstimate(local)!!, 1e-10)
            repeat(12) { server.enqueue(answer("KENTO")) }
            val result = api.probe(local)
            assertTrue("✓" in result)
            assertEquals(3, server.requestCount)
            repeat(3) { assertFalse("PRIVATE-PERSONA" in server.takeRequest().body.readUtf8()) }
            assertEquals("", RequestHistory.read(local.id))
        }
    }
}
