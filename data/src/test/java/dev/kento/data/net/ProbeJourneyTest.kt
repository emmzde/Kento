package dev.kento.data.net

import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.Settings
import dev.kento.llm.Compatibility
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** The free catalogue check must never start the explicitly selected, potentially billable actions. */
class ProbeJourneyTest {
    private val model = ModelOption("demo", tools = false, priceIn = 1.0, priceOut = 2.0)
    private val initial = Settings(provider = "custom", baseUrl = "https://fixture.invalid/v1",
        model = model.id, catalog = listOf(model), apiKey = "fixture", id = "manual-probe")
    private fun account(option: ModelOption) = initial.copy(catalog = listOf(option))
    @After fun clear() = RequestHistory.resetAll()

    @Test fun connectingAndLoadingModelsNeverStartGenerationAndCacheUsesAnIdenticalPair() = runBlocking {
        MockWebServer().use { server ->
            val s = initial.copy(baseUrl = server.url("/v1").toString(), logRequests = true)
            val api = Provider()
            repeat(2) { server.enqueue(MockResponse().setBody("""{"data":[{"id":"demo"}]}""")) }
            assertTrue("1" in api.check(s))
            assertEquals(listOf("demo"), api.models(s).map { it.id })
            assertEquals(0.008, api.probeEstimate(s)!!, 1e-10)
            assertEquals(2, server.requestCount)
            repeat(2) {
                val req = server.takeRequest()
                assertEquals("GET", req.method)
                assertEquals("/v1/models", req.path)
            }
            for (cached in listOf(0, 0, 1200)) {
                val input = if (cached == 0) 10 else 1450
                server.enqueue(MockResponse().setBody("data: " +
                    """{"choices":[{"delta":{"content":"KENTO"},"finish_reason":"stop"}],"usage":{"prompt_tokens":$input,"completion_tokens":2,"prompt_cache_hit_tokens":$cached}}""" +
                    "\n\ndata: [DONE]\n\n"))
            }
            val report = api.probe(s)
            assertTrue(report, "Кэш: ✓" in report || "Cache: ✓" in report)
            assertEquals(5, server.requestCount)
            assertEquals("POST", server.takeRequest().method)
            val prefix = server.takeRequest().body.readUtf8()
            assertTrue("x!".repeat(740) in prefix)
            assertEquals(prefix, server.takeRequest().body.readUtf8())
            assertTrue(RequestHistory.read(s.id).isEmpty())
            val portable = RequestHistory.portable(s)
            val evidence = portable.forModel(s.model).evidence
            for (field in listOf("probeCache", "probeAnswer", "probeUsage")) {
                val proof = evidence.getValue(field)
                assertEquals("probe", proof.source)
                assertEquals("verified", proof.note)
                assertEquals(7L * 24 * 60 * 60 * 1000, proof.expiresAt!! - proof.at)
            }
            assertTrue(portable.forModel("other").evidence.isEmpty())
            assertFalse("KENTO" in portable.toJson())
            RequestHistory.reset(s)
            assertTrue(RequestHistory.portable(s).forModel(s.model).evidence.isEmpty())
        }
    }

    @Test fun manualProfilesNeverReceiveProbeRulesAndNoSyntheticContentEntersHistory() = runBlocking {
        val s = initial.copy(compatibility = Compatibility(autoTune = false))
        Probe.run(s) { settings, _, _, _, _, _ ->
            assertFalse(settings.logRequests)
            assertTrue(settings.fallbacks.isEmpty())
            flowOf(Delta("KENTO", usage = Reported(10, 4, 1, 0)))
        }
        assertTrue(RequestHistory.learned(s).isEmpty())
        assertTrue(RequestHistory.portable(s).forModel(s.model).evidence.isEmpty())
    }

    @Test fun unavailableOrIncompletePricesAndUnboundedInputsCannotStartEvenWithExplicitAction() = runBlocking {
        val api = Provider()
        val blocked = listOf(
            account(model.copy(priceIn = null)), account(model.copy(priceOut = null)),
            account(model.copy(priceIn = -0.01)), account(model.copy(priceOut = Double.POSITIVE_INFINITY)),
            account(model.copy(priceCached = Double.NaN)), account(model.copy(priceCacheWrite = 30.0)),
            account(model.copy(pricePerRequest = 0.005)), account(model.copy(available = false)),
            initial.copy(compatibility = Compatibility(outputField = "options")),
            initial.copy(compatibility = Compatibility(rename = mapOf("temperature" to "n"))),
            initial.copy(needsReview = true),
            initial.copy(provider = "ollama", baseUrl = "http://127.0.0.1:11434", catalog = emptyList()),
            initial.copy(provider = "ollama", baseUrl = "http://127.0.0.1:11434", model = "demo-cloud",
                catalog = listOf(model.copy(id = "demo-cloud", priceIn = 0.0, priceOut = 0.0)))
        )
        var called = false
        blocked.forEach { s ->
            assertNull(api.probeEstimate(s))
            val failure = runCatching {
                Probe.run(s) { _, _, _, _, _, _ -> called = true; flowOf(Delta("")) }
            }.exceptionOrNull()
            assertTrue(failure is ProviderIssue)
        }
        assertFalse(called)
    }

    @Test fun stopOnActualChargeAtTheCeilingOrExhaustedBudgetEvenWithTinyTokenTotals() = runBlocking {
        val s = account(model.copy(tools = true, efforts = listOf("off", "high")))
        val ceiling = Provider().probeEstimate(s)!!
        for (charge in listOf(ceiling, 0.05)) {
            var count = 0
            Probe.run(s) { _, _, _, _, _, _ ->
                count++
                flowOf(Delta("KENTO", usage = Reported(1, 1, 0, 0, charged = charge)))
            }
            assertEquals(1, count)
        }
        var attempts = 0
        val problem = runCatching {
            Probe.run(s) { _, _, _, _, _, _ ->
                attempts++
                throw ProviderIssue("local", code = "local_spending_limit")
            }
        }.exceptionOrNull()
        assertEquals("local_spending_limit", (problem as ProviderIssue).code)
        assertEquals(1, attempts)
    }

    @Test fun parallelRequiresTwoDistinctCallsAndAValidResultWithoutAnExternalTool() = runBlocking {
        val s = account(model.copy(tools = true))
        val single = ToolCall("a", "echo_probe", """{"word":"KENTO"}""")
        val parallel = ToolCall("b", "echo_probe", """{"word":"CHECK"}""")
        for (second in listOf(parallel, single, single.copy(id = "b"), parallel.copy(name = "not_requested"),
            parallel.copy(arguments = """{"word":"CHECK","extra":"unexpected"}"""))) {
            var replies = 0
            val report = Probe.run(s) { _, turns, _, choice, _, _ ->
                if (choice == "echo_probe") flowOf(Delta("", tool = single), Delta("", tool = second))
                else {
                    if (choice == "none") {
                        replies++
                        assertEquals(listOf("a", "b"), turns.filter { it.role == "tool" }.map { it.callId })
                    }
                    flowOf(Delta("KENTO", usage = Reported(12, 4, 5, 0)))
                }
            }
            val accepted = "Параллельные вызовы: ✓" in report || "Parallel calls: ✓" in report
            assertEquals(second == parallel, accepted)
            assertEquals(if (accepted) 1 else 0, replies)
        }
    }

    @Test fun reasoningModeEffectNeedsEvidenceFromTheSameInputEvenWhenNoThoughtTextIsShown() = runBlocking {
        val s = account(model.copy(efforts = listOf("off","high")))
        for (changed in listOf(false, true)) {
            val seen = mutableListOf<Pair<String?, List<Turn>>>()
            val report = Probe.run(s) { _, turns, _, _, _, effort ->
                seen += effort to turns
                val observed = if (effort == "high" || !changed) 2L else 0L
                flowOf(Delta("KENTO", usage = Reported(10, 4, 1, observed)))
            }
            assertEquals(listOf("off","high"), seen.map { it.first })
            assertEquals(seen.first().second, seen.last().second)
            assertEquals(changed, "Изменение режима: ✓" in report || "Mode change: ✓" in report)
        }
    }
}
