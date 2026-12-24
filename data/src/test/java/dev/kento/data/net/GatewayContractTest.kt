package dev.kento.data.net

import dev.kento.data.settings.Settings
import dev.kento.llm.Compatibility
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class GatewayContractTest {
    private val api = Provider(backoff = emptyList())
    private fun MockWebServer.account(profile: Compatibility = Compatibility()) = Settings(
        id = "mock", provider = "custom", model = "claude-model", apiKey = "fake-account",
        baseUrl = url("/v1").toString(), compatibility = profile)
    private fun json(text: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(text)
    @After fun cleanup() = RequestHistory.resetAll()

    @Test fun explicitNewApiPricingAddsOnlyPublishedRoutesAndRatesForTheUserGroup() = runBlocking {
        MockWebServer().use { host ->
            val p = Compatibility(engine = "newapi", pricingPath = "api/pricing", group = "team",
                currency = "USD", quotaPerUnit = 500000.0, authHeader = "Authorization")
            val s = host.account(p)
            host.enqueue(json("""{"data":[{"id":"claude-model"},{"id":"other"}]}"""))
            host.enqueue(json("""{
                "group_ratio":{"team":0.5},
                "data":[{"model_name":"claude-model","supported_endpoint_types":["anthropic","openai"],
                 "enable_groups":["team"],"model_ratio":2,"quota_type":0,"completion_ratio":3,"cache_ratio":0.1},
                 {"model_name":"other","enable_groups":["other"],"model_ratio":2,"quota_type":0,"completion_ratio":3},
                 {"model_name":"not-in-key","model_ratio":1,"quota_type":0,"completion_ratio":1}]
            }"""))
            val options = api.models(s)
            assertEquals(listOf("claude-model", "other"), options.map { it.id })
            assertEquals(2.0, options.first().priceIn!!, 1e-10)
            assertEquals(6.0, options.first().priceOut!!, 1e-10)
            assertEquals(0.2, options.first().priceCached!!, 1e-10)
            assertNull(options.last().priceIn)
            assertEquals("Bearer fake-account", host.takeRequest().getHeader("Authorization"))
            val public = host.takeRequest()
            assertEquals("/api/pricing", public.path)
            assertNull(public.getHeader("Authorization"))
            assertEquals("anthropic", RequestHistory.effective(s).protocol)
            assertEquals("auto", RequestHistory.effective(s.copy(model = "other")).protocol)
            host.enqueue(MockResponse().setBody("data: {\"type\":\"message_stop\"}\n\n"))
            api.stream(s, listOf(Turn("user", "ok"))).toList()
            assertEquals("/v1/messages", host.takeRequest().path)
        }
    }

    @Test fun gatewayBalancesAreNeverSilentlyConvertedToDollars() = runBlocking {
        MockWebServer().use { host ->
            val one = host.account(Compatibility(engine = "oneapi", currency = "CNY"))
            host.enqueue(json("""{"hard_limit_usd":40}"""))
            host.enqueue(json("""{"total_usage":250}"""))
            assertEquals(Balance(37.5, "CNY", 2.5), api.balances.text(one))
            assertEquals("/v1/dashboard/billing/subscription", host.takeRequest().path)
            assertEquals("/v1/dashboard/billing/usage", host.takeRequest().path)
            val new = host.account(Compatibility(engine = "newapi"))
            host.enqueue(json("""{"data":{"total_available":900,"total_used":100,"unlimited_quota":false}}"""))
            assertEquals(Balance(900.0, "quota", 100.0), api.balances.text(new))
            assertEquals("/api/usage/token/", host.takeRequest().path)
            val lite = host.account(Compatibility(engine = "litellm"))
            host.enqueue(json("""{"info":{"max_budget":15,"spend":1}}"""))
            assertEquals(Balance(14.0, "USD", 1.0), api.balances.text(lite))
            val req = host.takeRequest()
            assertEquals("/key/info", req.path)
            assertEquals("Bearer fake-account", req.getHeader("Authorization"))
            RequestHistory.record(lite, true, "", 100L, 500L, 12, "", emptyList(), cost = 0.5)
            host.enqueue(json("""{"info":{"max_budget":15,"spend":2}}"""))
            api.balances.text(lite)
            assertTrue("×2.000" in RequestHistory.stability(lite.id, lite.model))
        }
    }

    @Test fun passiveGatewayRecognitionDoesNotTriggerAnyAdditionalEndpoint() = runBlocking {
        MockWebServer().use { host ->
            val s = host.account()
            host.enqueue(json("""{"engine":"New API","data":[{"id":"claude-model"}]}"""))
            assertEquals("claude-model", api.models(s).single().id)
            assertTrue("engine:newapi" in RequestHistory.learned(s))
            assertNull(api.balances.text(s))
            assertEquals(1, host.requestCount)
            host.enqueue(json("""{"error":{"message":"无可用渠道"}}""").setResponseCode(403))
            val err = runCatching { api.stream(s, listOf(Turn("user", "test"))).toList() }.exceptionOrNull() as ProviderIssue
            assertEquals("no_channel", err.code)
            assertTrue(RequestHistory.unavailable(s))
            host.enqueue(json("""{"data":[{"id":"claude-model"}]}"""))
            assertFalse(api.models(s).single().available)
            assertFalse(RequestHistory.unavailable(s.copy(id = "other-account")))
        }
    }

    @Test fun explicitOllamaPathUsesTagsAndSelectedModelOnly() = runBlocking {
        MockWebServer().use { host ->
            val s = host.account().copy(baseUrl = host.url("/api/tags").toString(), model = "demo", apiKey = "")
            host.enqueue(json("""{"models":[{"model":"demo"},{"model":"other"}]}"""))
            host.enqueue(json("""{"capabilities":["tools","thinking"],"model_info":{"demo.context_length":8192}}"""))
            val model = api.models(s).first()
            assertEquals(8192, model.contextLength)
            assertTrue(model.tools == true)
            assertEquals(2, host.requestCount)
            assertEquals("/api/tags", host.takeRequest().path)
            assertEquals("/api/show", host.takeRequest().path)
            host.enqueue(json("""{"message":{"content":"ok"},"done":true}"""))
            assertEquals("ok", api.stream(s, listOf(Turn("user", "test"))).toList().first().text)
            assertEquals("/api/chat", host.takeRequest().path)
        }
    }
}
