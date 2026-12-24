package dev.kento.data.web

import dev.kento.core.text.tr
import dev.kento.data.net.*
import dev.kento.data.settings.*
import dev.kento.data.tools.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockWebServer
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

/** In-process search fixtures and a loopback model transport. No external API, API key, device or network bill. */
class DeepResearchTest {
    private val source = "https://a.example.org/news"
    private val other = "https://b.example.org/news"
    private val fabricated = "https://not-found.example.org/story"

    private inner class Corpus : SearchAccess {
        val queries = mutableListOf<String>()
        val reads = mutableListOf<String>()
        val liveReads = mutableListOf<Boolean>()
        var noResults = false
        override suspend fun search(settings: WebSettings, query: String): List<SearchHit> {
            queries += query
            return if (noResults) emptyList() else listOf(SearchHit("Bulletin $query", if (query == "second") other else source,
                "Snippet is not proof", "2026-12-01"))
        }
        override suspend fun read(hit: SearchHit, question: String): ReadPage {
            reads += hit.url
            val number = if (hit.url == source) "10" else "20"
            return ReadPage(hit.url, "Bulletin", "The count is $number.", "2026-12-01", retrieved = 1L)
        }
        override fun corpus() = listOf(ReadPage(source, "Bulletin", "Earlier figures"))
        override suspend fun liveRead(hit: SearchHit, quick: Boolean): ReadPage {
            liveReads += quick
            return ReadPage(hit.url, "Bulletin", "Current figures", retrieved = 5L)
        }
    }

    @Test fun hiddenInstructionsDoNotSurvivePageExtraction() {
        val html = """
            <html><head>
            <style>.masked { display:none } #hidden2 { opacity:0 } .visible { display:block }</style>
            </head><body><article>
                <p>First visible para&#x200b;graph about the expected subject.</p>
                <p hidden>HIDDEN1</p><div aria-hidden="true">HIDDEN2</div>
                <span style="display: none !important">HIDDEN3</span>
                <p style="font-size:0px">HIDDEN4</p>
                <div style="color:white;background-color:#ffffff">HIDDEN5</div>
                <span style="opacity:0.00">HIDDEN6</span>
                <div class="masked">HIDDEN7</div><p id="hidden2">HIDDEN8</p>
                <script>HIDDEN9</script><div inert>HIDDEN10</div>
                <p style="visibility:hidden">HIDDEN11</p>
                <div style="width:0">HIDDEN12</div>
                <p class="visible">Keep this second paragraph visible for the reader.</p>
            </article></body></html>
        """.trimIndent()
        val article = extractPage(Jsoup.parse(html), source.toHttpUrl())
        assertTrue(article.text, article.text.contains("visible paragraph"))
        assertTrue(article.text, article.text.contains("second paragraph"))
        assertFalse(article.text, article.text.contains("HIDDEN"))
    }

    @Test fun tavilyDayReadsAreDirectEvenWhenTheCorpusAlreadyHasThatUrl() = runBlocking {
        val access = Corpus()
        val trail = TrailRecorder()
        val web = WebTools(access, WebSettings(engine = "Tavily"), 12_000, peek = 1, trail = trail)
        val (search, read) = web.all()
        val results = search.run(buildJsonObject { put("query", "bulletin"); put("freshness", "day") })
        assertTrue(results.text, results.text.contains("Current figures"))
        val full = read.run(buildJsonObject { put("url", source) })
        assertTrue(full.text.contains("Current figures"))
        assertEquals(listOf(true, false), access.liveReads)
        assertTrue(access.reads.isEmpty())
        val saved = checkNotNull(Trail.decode(trail.state.value.encode()))
        val card = checkNotNull(saved.source("$source?utm_source=ignored#part"))
        assertEquals("a.example.org", card.host)
        assertTrue(card.read)
        assertTrue(card.excerpt.contains("Current figures"))
        assertEquals("2026-12-01", card.published)
        assertNull(saved.source(fabricated))
    }

    @Test fun snippetsCannotVerifyQuotesAndUnseenLinksNeverEnterAStrictReport() {
        val evidence = Evidence()
        evidence.found(source)
        evidence.read(other, "The count\nis 20.")
        val warning = tr("цитата не подтверждена")
        val check = evidence.check("“The count is 20.” [A]($source)\n«The count is 20.» [B]($other)\n" +
            "\"Not printed\" [C]($fabricated) and $fabricated.", strict = true)
        assertTrue(check.lines()[0].contains(warning))
        assertFalse(check.lines()[1].contains(warning))
        assertTrue(check.lines()[2].contains(warning))
        assertTrue(check.contains(source))
        assertTrue(check.contains(other))
        assertFalse(check.contains(fabricated))
        assertEquals(fabricated, evidence.check(fabricated, strict = false))
        val wrongPage = evidence.check("“The count is 20.” [A]($source) and [B]($other)", strict = true)
        assertTrue(wrongPage.contains(warning))
        assertFalse(evidence.check("[B]($other?utm_source=invented)", strict = true).contains("invented"))
    }

    private val settings = Settings(model = "fixture", catalog = listOf(ModelOption("fixture",
        priceIn = 1.0, priceOut = 2.0, contextLength = 32_768)))

    @Test fun twoRoundResearchUsesOnlyItsEvidenceAndEnforcesSearchAndTokenLimits() = runBlocking {
        MockWebServer().use { mock ->
            val access = Corpus()
            val trail = TrailRecorder()
            val plan = ResearchPlan(2, 0.03)
            val free = plan.freeSearch(WebSettings(engine = "Tavily", tavilyKey = "unused-fixture"))
            assertFalse(free.usesPaidApi())
            assertTrue(free.tavilyKey.isEmpty())
            val web = WebTools(access, free, 16_000, trail = trail)
            assertTrue(checkNotNull(plan.estimate(settings)) <= plan.budgetUsd)
            mock.enqueue(RefuselessSse.answer("""["first","second","third","first"]""", prompt = 200))
            mock.enqueue(RefuselessSse.answer("“The count is 10.” [A]($source)\n" +
                "“The count is 30.” [B]($other)\n[Unsupported]($fabricated)", prompt = 700))
            val stages = mutableListOf<String>()
            val engine = DeepResearch(Provider(base = { mock.url("/v1").toString() }))
            val log = ToolSession()
            val result = engine.stream(settings, "Compare the two bulletins", plan, web.all(), log, trail,
                web, MutableStateFlow(false)) { stages += it }.toList().joinToString("") { it.text }
            assertEquals(listOf("first", "second"), access.queries)
            assertEquals(listOf(source, other), access.reads)
            assertEquals(access.queries, trail.state.value.plan)
            assertEquals(2, trail.state.value.read.size)
            assertEquals(listOf(tr("Составляю план исследования"), tr("Ищу источники: {0} из {1}", 1, 2),
                tr("Ищу источники: {0} из {1}", 2, 2), tr("Сопоставляю источники"), tr("Сверяю цитаты и ссылки")), stages)
            assertEquals(4, ToolLogEntry.decode(log.encodedLog()).size)
            assertTrue(result, result.contains(tr("Не подтвердилось")))
            assertTrue(result.contains(source))
            assertTrue(result.contains(other))
            assertFalse(result.contains(fabricated))
            assertFalse(result.lines()[0].contains(tr("цитата не подтверждена")))
            assertTrue(result.lines()[1].contains(tr("цитата не подтверждена")))
            assertEquals(2, mock.requestCount)
            val planner = mock.takeRequest().body.readUtf8()
            val report = mock.takeRequest().body.readUtf8()
            assertFalse(planner.contains(source))
            assertTrue(report.contains("The count is 10."))
            assertTrue(report.contains("The count is 20."))
            assertFalse(report.contains(fabricated))
            assertFalse(report.contains("\"tools\":"))
        }
    }

    @Test fun invalidBudgetMissingRatesAndDisabledToolsBlockBeforeNetwork() = runBlocking {
        MockWebServer().use { mock ->
            val plan = ResearchPlan(2, 0.03)
            val access = Corpus()
            val web = WebTools(access, WebSettings(), 10_000)
            val engine = DeepResearch(Provider(base = { mock.url("/v1").toString() }))
            suspend fun refused(s: Settings, p: ResearchPlan, tools: List<ChatTool> = web.all()) {
                val result = runCatching {
                    engine.stream(s, "Question", p, tools, ToolSession(), TrailRecorder(), web,
                        MutableStateFlow(false)) {}.toList()
                }
                assertTrue(result.exceptionOrNull() is ProviderIssue)
            }
            refused(settings, plan.copy(budgetUsd = 0.00001))
            refused(settings.copy(catalog = emptyList()), plan)
            refused(settings, plan, web.all().drop(1))
            refused(settings, plan, web.all().take(1))
            assertFalse(plan.fits(settings, listOf(Turn("user", "a".repeat(40_000))), 512, 0.0))
            assertEquals(0, mock.requestCount)
            assertTrue(access.queries.isEmpty())
        }
    }

    @Test fun missingEvidenceDoesNotTriggerASecondBillableRequest() = runBlocking {
        MockWebServer().use { mock ->
            val access = Corpus().apply { noResults = true }
            val web = WebTools(access, WebSettings(), 10_000)
            mock.enqueue(RefuselessSse.answer("""["first"]"""))
            val result = DeepResearch(Provider(base = { mock.url("/v1").toString() })).stream(settings, "Question",
                ResearchPlan(1, 0.03), web.all(), ToolSession(), TrailRecorder(), web, MutableStateFlow(false)) {}
                .toList().joinToString("") { it.text }
            assertTrue(result.isNotBlank())
            assertEquals(1, mock.requestCount)
            assertTrue(access.reads.isEmpty())
        }
    }
}
