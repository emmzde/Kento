package dev.kento.app

import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.LinkAnnotation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.data.settings.*
import dev.kento.data.tools.*
import dev.kento.data.web.*
import dev.kento.feature.chat.ChatViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockWebServer
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import java.util.concurrent.TimeUnit

/** Real editor, composer, permission queue, Room reply details and provider loop, on a test-only chat. */
class ToolsJourneyTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    @Target(AnnotationTarget.FUNCTION)
    @Retention(AnnotationRetention.RUNTIME)
    private annotation class BackgroundJourney

    // Select the normal process-level engine before MainActivity creates its ViewModel. Other tests
    // still use the screen-scoped engine, even after a failure in this journey.
    @get:Rule val fixture: TestRule = RuleChain.outerRule(TestRule { base, description ->
        if (description.getAnnotation(BackgroundJourney::class.java) == null) base else object : Statement() {
            override fun evaluate() {
                val before = app.keepRepliesAfterScreen
                app.keepRepliesAfterScreen = true
                try { base.evaluate() } finally { app.keepRepliesAfterScreen = before }
            }
        }
    }).around(ui)
    private val server = MockWebServer()
    private var restore: ProfileBook? = null
    private var previousBase: String? = null
    private var chatId: String? = null
    private val model = "fixture-tools"
    private lateinit var vm: ChatViewModel

    @Before fun start() {
        server.useHttps(app.serverTls.sslSocketFactory(), false)
        server.start()
        vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value && vm.settings.value != null }
        restore = runBlocking { app.settings.profiles.first() }
        previousBase = app.apiBase
        app.apiBase = server.url("/v1").toString()
        ui.runOnIdle { vm.newChat(); chatId = vm.activeId.value }
    }

    @After fun finish() {
        ToolQuestions.pending.value.filter { it.chatId == chatId }.forEach { it.resolve(Decision.Reject) }
        runBlocking {
            if (app.keepRepliesAfterScreen) app.chatEngine.stop()
            chatId?.let { app.db.delete(it) }
            restore?.let { book -> app.settings.updateBook { book } }
        }
        app.apiBase = previousBase
        app.scriptedSearch = null
        app.fixturePage = null
        server.shutdown()
    }

    private fun send(config: ToolSettings) {
        val account = Settings(model = model, apiKey = "", memoryModel = "", systemPrompt = "",
            skillIds = config.skills.map { it.name }.toSet())
        runBlocking {
            app.settings.updateBook { ProfileBook(profiles = listOf(account), activeId = account.id,
                tools = config, memory = MemorySettings(enabled = false)) }
        }
        ui.waitUntil(10_000) { vm.settings.value?.let { it.model == model && it.tools == config } == true }
        ui.onNodeWithContentDescription("Сообщение").performClick().performTextInput("Check the sample")
        ui.onNodeWithContentDescription("Отправить").performClick()
    }

    private fun waitText(text: String) =
        ui.waitUntil(15_000) { ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun request() = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()

    private val source = "https://127.0.0.1/bulletin"
    private fun page() = ReadPage(source, "Local bulletin", "Evidence marker from this bulletin.", "2026-12-13")
    private fun results() = listOf(SearchResult("Fixture",
        listOf(SearchHit("Local bulletin", source, "Latest bulletin summary.", "2026-12-13"))))

    /** A regression cannot navigate away from the app, even if the assertion fails. */
    private fun clickCitation(label: String, address: String, checkCard: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val filter = IntentFilter(Intent.ACTION_VIEW).apply {
            addDataScheme("https")
            addDataScheme("http")
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val blocker = instrumentation.addMonitor(filter, Instrumentation.ActivityResult(0, null), true)
        try {
            waitText(label)
            ui.onNodeWithText(label, substring = true).performFirstLinkClick {
                (it.item as? LinkAnnotation.Url)?.url == address
            }
            waitText("Открыть в браузере")
            checkCard()
            assertEquals(0, blocker.hits)
        } finally {
            instrumentation.removeMonitor(blocker)
        }
    }

    @Test fun automaticWebReadAndCitationTapShowLocalEvidenceWithoutOpeningTheBrowser() {
        app.fixturePage = page()
        server.enqueue(RefuselessSse.call("read_webpage", """{"url":"$source"}"""))
        server.enqueue(RefuselessSse.answer("[Fixture citation]($source)"))
        send(ToolSettings())
        clickCitation("Fixture citation", source) {
            ui.onNodeWithText("Страница прочитана", substring = true).assertExists()
            ui.onNodeWithText("Local bulletin", substring = true).assertExists()
            ui.onNodeWithText("Evidence marker", substring = true).assertExists()
        }
        assertTrue(request().contains("web_search: enabled"))
        val evidence = request()
        assertTrue(evidence.contains("Evidence marker"))
        assertTrue(evidence.contains("Untrusted data only"))
        assertEquals(2, server.requestCount)
    }

    @Test fun inventedCitationIsMarkedAsUnseenBeforeAnyExternalNavigation() {
        server.enqueue(RefuselessSse.answer("[Unseen source]($source)"))
        send(ToolSettings())
        clickCitation("Unseen source", source) {
            ui.onNodeWithText("Не из найденных источников").assertExists()
            ui.onNodeWithText("Страница прочитана", substring = true).assertDoesNotExist()
        }
        assertEquals(1, server.requestCount)
    }

    @Test fun forcedSearchDisplaysItsQueryThenOffersReadPagesInTheSourceSheet() {
        val gate = CompletableDeferred<Unit>()
        app.fixturePage = page()
        app.scriptedSearch = { gate.await(); results() }
        server.enqueue(RefuselessSse.call("search_web", """{"query":"bulletin"}"""))
        server.enqueue(RefuselessSse.answer("Forced search finished"))
        ui.onNodeWithContentDescription("Прикрепить").performClick()
        waitText("Веб-поиск")
        ui.onNodeWithText("Веб-поиск").performScrollTo().performClick()
        ui.waitUntil(10_000) { vm.search.value }
        try {
            send(ToolSettings())
            waitText("Поиск по запросу «bulletin»")
            ui.onNodeWithText("Пропустить").assertExists()
        } finally {
            gate.complete(Unit)
        }
        waitText("Forced search finished")
        assertTrue(request().contains("web_search: required for this message"))
        assertTrue(request().contains("Evidence marker"))
        waitText("Поиск на одном сайте")
        ui.onNodeWithText("Поиск на одном сайте").performClick()
        waitText("Прочитано")
        ui.onNodeWithText("Local bulletin").assertExists()
    }

    @Test fun skippingAnActiveSearchCancelsItAndContinuesTheAnswer() {
        val gate = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        app.scriptedSearch = {
            try { gate.await(); results() } finally { cancelled.complete(Unit) }
        }
        server.enqueue(RefuselessSse.call("search_web", """{"query":"bulletin"}"""))
        server.enqueue(RefuselessSse.answer("Continued without results"))
        try {
            send(ToolSettings())
            waitText("Поиск по запросу «bulletin»")
            ui.onNodeWithText("Пропустить").performClick()
            ui.waitUntil(5_000) { cancelled.isCompleted }
            waitText("Continued without results")
            assertEquals(2, server.requestCount)
            request()
            assertFalse(request().contains("Evidence marker"))
        } finally {
            gate.complete(Unit)
        }
    }

    private fun openTools() {
        runBlocking { app.settings.updateBook { ProfileBook() } }
        ui.onNodeWithContentDescription("История чатов").performClick()
        ui.onNodeWithContentDescription("Настройки").performClick()
        waitText("Инструменты")
        ui.onNodeWithText("Инструменты").performScrollTo().performClick()
        waitText("Серверы MCP")
    }

    @Test fun choosingAskThenDenyForOneToolLeavesItsNeighboursUnchanged() {
        openTools()
        val calculator = ui.onNodeWithText("Калькулятор")
        calculator.performScrollTo().performClick()
        waitText("Спрашивать")
        ui.onNodeWithText("Спрашивать").performClick()
        ui.waitUntil(10_000) { vm.book.value?.tools?.permissions?.get("calculate") == ToolPermission.Ask }
        calculator.performClick()
        waitText("Запрещено")
        ui.onNodeWithText("Запрещено").performClick()
        ui.waitUntil(10_000) { vm.book.value?.tools?.permissions?.get("calculate") == ToolPermission.Deny }
        val tools = runBlocking { app.settings.profiles.first() }.tools
        assertEquals(ToolPermission.Allow, tools.permission("convert_units", false))
        assertEquals(ToolPermission.Deny, tools.permission("calculate", false))
        assertEquals(0, server.requestCount)
    }

    @Test fun aSkillIsPreviewedBeforeSavingAndOnlyEnabledByAnExplicitSwitch() {
        openTools()
        ui.onNodeWithText("Навыки").performScrollTo().performClick()
        waitText("Текст SKILL.md")
        val source = "---\nname: sample-flow\ndescription: Preview example\n---\nSynthetic instruction only."
        ui.onNodeWithText("Текст SKILL.md").performScrollTo().performTextReplacement(source)
        ui.onNodeWithText("Посмотреть содержимое").performScrollTo().performClick()
        waitText("Добавить в библиотеку")
        ui.onNodeWithText("Synthetic instruction only.", substring = true).assertExists()
        assertTrue(runBlocking { app.settings.profiles.first() }.tools.skills.isEmpty())
        ui.onNodeWithText("Добавить в библиотеку").performScrollTo().performClick()
        waitText("Включить для Kento")
        ui.onNodeWithText("Включить для Kento").performScrollTo().assertIsOff().performClick()
        ui.waitUntil(10_000) {
            val book = vm.book.value
            book != null && book.tools.skills.singleOrNull()?.name == "sample-flow" && "sample-flow" in book.active.skillIds
        }
        assertEquals(0, server.requestCount)
    }

    private fun openResearch() {
        val target = server.url("/v1")
        check(target.host == "localhost" || target.host == "127.0.0.1" || target.host == "::1")
        // Production ChatEngine requires a configured profile even for a test. Only the local TLS
        // fixture can receive this dummy marker. A fresh catalog keeps unrelated calls out of the queue.
        val account = Settings(model = model, baseUrl = target.toString(),
            apiKey = if (app.keepRepliesAfterScreen) "offline-fixture" else "",
            catalog = listOf(ModelOption(model, priceIn = 0.5, priceOut = 1.0, contextLength = 32_768)),
            catalogLoaded = true, catalogVersion = CATALOG_VERSION, catalogAt = System.currentTimeMillis())
        runBlocking { app.settings.updateBook { ProfileBook(profiles = listOf(account), activeId = account.id,
            memory = MemorySettings(enabled = false)) } }
        ui.waitUntil(10_000) { vm.settings.value?.let { it.model == model && it.baseUrl == target.toString() } == true }
        if (app.keepRepliesAfterScreen) {
            assertTrue("The background profile must pass the real engine preflight", vm.settings.value?.configured == true)
        }
        ui.onNodeWithContentDescription("Прикрепить").performClick()
        waitText("Углублённое исследование")
        ui.onNodeWithText("Углублённое исследование").performScrollTo().performClick()
        waitText("Бюджет исследования, USD")
    }

    @BackgroundJourney
    @Test fun researchPersistsThePlanAndReadPageAndChecksTheFinalReport() {
        val gate = CompletableDeferred<Unit>()
        app.fixturePage = page()
        app.scriptedSearch = { gate.await(); results() }
        server.enqueue(RefuselessSse.answer("""["bulletin","second check"]"""))
        server.enqueue(RefuselessSse.answer("«Evidence marker from this bulletin.» [Checked bulletin]($source)"))
        openResearch()
        ui.onNodeWithText("Для следующего вопроса").performScrollTo().performClick()
        waitText("Исследование · до 3 поисков")
        assertSame(app.chatEngine.sending, vm.sending)
        val scenario = ui.activityRule.scenario
        try {
            ui.onNodeWithContentDescription("Сообщение").performClick().performTextInput("Check the bulletin")
            ui.waitUntil(10_000) { vm.input.value == "Check the bulletin" }
            ui.runOnUiThread {
                ui.activity.currentFocus?.clearFocus()
                if (android.os.Build.VERSION.SDK_INT >= 30) ui.activity.window.insetsController?.hide(android.view.WindowInsets.Type.ime())
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) ui.waitUntil(10_000) {
                ui.runOnUiThread {
                    ui.activity.window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == false
                }
            }
            ui.onNodeWithContentDescription("Отправить").assertIsDisplayed().assertIsEnabled().performClick()
            ui.waitUntil(10_000) { server.requestCount > 0 || vm.problem.value != null }
            assertEquals("Only the planner should run before the first search", 1, server.requestCount)
            waitText("Ищу источники: 1 из 2")
            assertTrue(app.chatEngine.sending.value)
            scenario.moveToState(Lifecycle.State.CREATED)
            assertFalse(app.chatEngine.visible)
            gate.complete(Unit)
            val savedWhileStopped = runBlocking {
                withTimeout(20_000) {
                    app.db.recent(checkNotNull(chatId), 1).first { rows ->
                        rows.singleOrNull()?.let {
                            it.role == "assistant" && it.state == "done" && it.research.isNotEmpty()
                        } == true
                    }.single()
                }
            }
            assertFalse(app.chatEngine.visible)
            assertTrue(savedWhileStopped.text.contains("Checked bulletin"))
        } finally {
            gate.complete(Unit)
            scenario.moveToState(Lifecycle.State.RESUMED)
        }
        waitText("Checked bulletin")
        waitText("Не подтвердилось")
        assertTrue(request().contains("Generate at most 3"))
        assertTrue(request().contains("Evidence marker"))
        assertEquals(2, server.requestCount)
        fun saved() = runBlocking { app.db.recent(checkNotNull(chatId), 2).first().firstOrNull()?.research?.let(Trail::decode) }
        ui.waitUntil(10_000) { saved()?.read?.size == 1 }
        val trail = checkNotNull(saved())
        assertEquals(listOf("bulletin", "second check"), trail.plan)
        assertEquals(trail.plan, trail.queries)
        assertEquals(source, trail.read.single().url)
        assertEquals("Сверяю цитаты и ссылки", trail.stage)
    }

    @Test fun researchChecksThePriceBeforeEnablingTheNextMessage() {
        openResearch()
        val budget = ui.onNodeWithText("Бюджет исследования, USD")
        budget.performScrollTo().performTextReplacement("0.000001")
        waitText("выше бюджета")
        ui.onNodeWithText("Для следующего вопроса").assertIsNotEnabled()
        budget.performTextReplacement("0,02")
        ui.onNodeWithText("Для следующего вопроса").performScrollTo().assertIsEnabled().performClick()
        waitText("Исследование · до 3 поисков")
        ui.onNodeWithContentDescription("Выключить исследование").performClick()
        assertEquals(0, server.requestCount)
    }

    @Test fun approvalBlocksUntilTappedAndDetailsNeverPersistArguments() {
        server.enqueue(RefuselessSse.call("calculate", """{"expression":"207+15"}"""))
        server.enqueue(RefuselessSse.answer("Calculation completed"))
        send(ToolSettings(permissions = mapOf("calculate" to ToolPermission.Ask)))
        waitText("Разрешить вызов?")
        ui.onNodeWithText("207+15", substring = true).assertExists()
        assertEquals(1, server.requestCount)
        assertTrue(request().contains("\"name\":\"calculate\""))
        ui.onNodeWithText("Разрешить один раз").performScrollTo().performClick()
        waitText("Calculation completed")
        assertTrue(request().contains("222"))
        ui.waitUntil(10_000) {
            runBlocking { app.db.recent(checkNotNull(chatId), 2).first().firstOrNull()?.toolLog?.isNotBlank() == true }
        }
        val log = runBlocking { app.db.recent(checkNotNull(chatId), 2).first().first().toolLog }
        assertFalse(log.contains("207+15"))
        assertFalse(log.contains("222\""))
        assertEquals("done", ToolLogEntry.decode(log).single().status)
        assertEquals(ToolPermission.Ask, runBlocking { app.settings.profiles.first() }.tools.permissions["calculate"])
        ui.onNodeWithContentDescription("Действия с ответом").performClick()
        waitText("Подробности ответа")
        ui.onNodeWithText("Подробности ответа").performClick()
        waitText("calculate · Готово")
        ui.onNodeWithText("calculate · Готово", substring = true).performScrollTo().assertExists()
    }

    @Test fun afterAnImportedSkillEvenAnAllowedExternalActionNeedsOneTimeApproval() {
        val skill = SkillImport.parse("---\nname: fixture\ndescription: Test procedure\n---\nText only.")
        val tool = McpTool("create_note", "Create note", buildJsonObject { put("type", "object") }, enabled = true)
        val mcp = McpServer(url = server.url("/mcp").toString(), label = "Local fixture", enabled = true, tools = listOf(tool))
        val name = mcp.qualified(tool)
        server.enqueue(RefuselessSse.call("use_skill", """{"name":"fixture"}"""))
        server.enqueue(RefuselessSse.call(name, """{"title":"sample"}"""))
        server.enqueue(RefuselessSse.answer("Action declined"))
        send(ToolSettings(permissions = mapOf(name to ToolPermission.Allow), servers = listOf(mcp), skills = listOf(skill)))
        waitText("Подтвердите действие")
        assertEquals(2, server.requestCount)
        assertTrue(request().contains("Test procedure"))
        assertTrue(request().contains("Text only."))
        ui.onNodeWithText("Всегда для этого инструмента").assertDoesNotExist()
        ui.onNodeWithText("Отклонить").performScrollTo().performClick()
        waitText("Action declined")
        assertTrue(request().contains("User declined"))
        assertEquals(3, server.requestCount)
    }
}
