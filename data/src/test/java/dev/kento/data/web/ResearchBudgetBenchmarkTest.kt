package dev.kento.data.web

import dev.kento.core.text.tr
import dev.kento.data.net.Provider
import dev.kento.data.net.RefuselessSse
import dev.kento.data.net.UsageMeter
import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.Settings
import dev.kento.data.settings.WebSettings
import dev.kento.data.tools.ToolSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** Deterministic budget regression, not a measurement of an external model's prices or quality. */
class ResearchBudgetBenchmarkTest {
    private fun frame(text: String, input: Int, output: Int) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(RefuselessSse.body(listOf(buildJsonObject { put("content", text) }), "stop", input, output))

    @Test fun oneThreeAndFiveRoundsStayInsideTheSyntheticBudget() = runBlocking {
        val model = ModelOption("budget-fixture", priceIn = 0.5, priceOut = 1.0, contextLength = 32_768)
        val settings = Settings(model = model.id, catalog = listOf(model))
        val totals = mutableListOf<Double>()
        for (rounds in listOf(1, 3, 5)) MockWebServer().use { mock ->
            val urls = (1..rounds).map { "https://source$it.example.org/news" }
            val quotes = (1..rounds).map { "Source number $it." }
            val queries = (1..rounds).map { "subject$it" }
            val pages = object : SearchAccess {
                override suspend fun search(settings: WebSettings, query: String): List<SearchHit> {
                    assertFalse(settings.usesPaidApi())
                    val index = queries.indexOf(query)
                    return listOf(SearchHit("Bulletin", urls[index], "Summary"))
                }
                override suspend fun read(hit: SearchHit, question: String) =
                    ReadPage(hit.url, hit.title, quotes[urls.indexOf(hit.url)])
            }
            val trail = TrailRecorder()
            val plan = ResearchPlan(rounds, 0.02)
            val web = WebTools(pages, plan.freeSearch(WebSettings()), 16_000, trail = trail)
            val draft = urls.indices.joinToString("\n") { "“${quotes[it]}” [Source](${urls[it]})" } +
                "\n[Unknown](https://unseen.example.org/fabricated)"
            mock.enqueue(frame(Json.encodeToString(queries), 128, 32))
            mock.enqueue(frame(draft, 300 + 600 * rounds, 120 + 16 * rounds))
            val meter = UsageMeter()
            val output = withContext(meter) {
                DeepResearch(Provider(base = { mock.url("/v1").toString() })).stream(settings, "Verify fixture",
                    plan, web.all(), ToolSession(), trail, web, MutableStateFlow(false)) {}
                    .toList().joinToString("") { it.text }
            }
            assertEquals(2, mock.requestCount)
            assertEquals(2, meter.value.requests)
            assertEquals(rounds, trail.state.value.read.size)
            assertTrue(urls.all { it in output })
            assertFalse(output.contains("unseen.example.org"))
            assertFalse(output.contains(tr("цитата не подтверждена")))
            assertTrue(output.contains(tr("Не подтвердилось")))
            val cost = meter.value.cost
            assertTrue(cost > 0 && cost <= plan.budgetUsd)
            assertEquals((366.0 + 316 * rounds) / 1_000_000.0, cost, 1e-12)
            totals += cost
        }
        assertEquals(3, totals.size)
        assertEquals(0.003942, totals.sum(), 1e-12)
    }
}
