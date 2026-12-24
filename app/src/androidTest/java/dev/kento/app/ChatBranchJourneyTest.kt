package dev.kento.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import dev.kento.data.db.SpendingLimits
import dev.kento.data.db.UsageEntry
import dev.kento.data.db.RequestBilling
import dev.kento.data.db.SpendingPeriod
import dev.kento.data.db.evaluate
import dev.kento.data.net.Usage
import dev.kento.data.memory.historyReplay
import dev.kento.data.settings.AssistantProfile
import dev.kento.data.settings.CATALOG_VERSION
import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.ModelRef
import dev.kento.data.settings.ProfileBook
import dev.kento.data.settings.Settings
import dev.kento.feature.chat.ChatViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.*
import org.junit.Assert.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** No real account is needed. Every provider response and usage figure is provided by the local fixture. */
class ChatBranchJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private val server = MockWebServer()
    private val chat = UUID.randomUUID().toString()
    private lateinit var vm: ChatViewModel
    private lateinit var previous: ProfileBook
    private var previousBase: String? = null
    private var temporaryId: String? = null
    private val samples = mutableListOf<UsageEntry>()
    private val models = listOf("test-main", "test-blue", "test-green")
    private fun action(text: String) = ui.onNodeWithContentDescription(text)
    private fun waitText(text: String) = ui.waitUntil(15_000L) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    private fun idle() = ui.waitUntil(15_000L) { !vm.sending.value && vm.page.value.rows.none { it.state == "active" } }

    /** Same QA-only screenshot channel as DesignShowcaseTest. All text in these scenes is fixture data. */
    private fun shot(name: String) {
        ui.waitForIdle()
        val instrument = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrument.waitForIdleSync()
        val bitmap = instrument.uiAutomation.takeScreenshot() ?: return
        try {
            val directory = java.io.File(app.getExternalFilesDir(null), "shots").apply { mkdirs() }
            java.io.File(directory, "chats-$name.png").outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally { bitmap.recycle() }
    }

    @Before fun setup() {
        server.useHttps(app.serverTls.sslSocketFactory(), false)
        server.start()
        previousBase = app.apiBase
        app.apiBase = server.url("/v1").toString()
        vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value && vm.settings.value != null }
        runBlocking {
            previous = app.settings.profiles.first()
            val account = Settings(id = "test-profile", apiKey = "local-fixture", model = models.first(),
                catalog = models.map { ModelOption(id = it, priceIn = 1.0, priceOut = 2.0, contextLength = 32_768) },
                catalogLoaded = true, catalogAt = System.currentTimeMillis(), catalogVersion = CATALOG_VERSION, promptClock = false)
            app.settings.updateBook { ProfileBook(profiles = listOf(account), activeId = account.id) }
            val first = app.db.start(chat, "Original question", account.model, connectionId = account.id)
            app.db.checkpoint(first, "Original answer", "", "done")
        }
        ui.runOnIdle { vm.select(chat) }
        ui.waitUntil(15_000) { vm.settings.value?.id == "test-profile" && vm.page.value.id == chat }
        waitText("Original answer")
    }

    @After fun cleanup() {
        ui.runOnIdle { vm.stop() }
        idle()
        runBlocking {
            app.db.delete(chat)
            temporaryId?.let { app.db.discardTemporary(it) }
            for (row in samples) app.database.openHelper.writableDatabase.execSQL(
                "DELETE FROM usage_ledger WHERE id=?", arrayOf(row.id))
            app.settings.updateBook { previous }
        }
        app.apiBase = previousBase
        server.shutdown()
    }

    @Test fun editingAndRetryingOnlyForkTheRequestedPair() {
        server.enqueue(RefuselessSse.answer("Edited answer", prompt = 350))
        ui.onNodeWithText("Original question").performClick()
        action("Изменить сообщение").performClick()
        action("Сообщение").performTextReplacement("Edited question")
        action("Отправить").performClick()
        waitText("Edited answer")
        idle()
        val body = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertTrue(body.contains("Edited question"))
        assertFalse(body.contains("Original answer"))
        assertFalse(body.contains("Original question"))
        shot("01-edit")
        action("Предыдущая ветка").performClick()
        waitText("Original answer")
        server.enqueue(RefuselessSse.answer("Retried answer", prompt = 400))
        action("Повторить ответ").performClick()
        waitText("Retried answer")
        idle()
        val next = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertTrue(next.contains("Original question"))
        assertFalse(next.contains("Edited question"))
        assertFalse(next.contains("Edited answer"))
        assertFalse(next.contains("Original answer"))
        val all = runBlocking { app.db.allMessages(chat) }
        assertEquals(5, all.size)
        assertEquals(all.first().id, all.last().parentId)
        assertEquals(listOf("Original answer", "Edited answer", "Retried answer"), all.filter { it.role == "assistant" }.map { it.text })
        assertTrue(all.last().ttftMs > 0)
        ui.onNodeWithText("Retried answer").performTouchInput { longClick() }
        ui.onNodeWithText("Подробности ответа").performClick()
        waitText("До первого фрагмента")
        waitText("Заполнение контекста")
    }

    @Test fun twoModelsActuallyRunConcurrentlyAndOnlyTheChosenPathContinues() {
        val both = CountDownLatch(2)
        val payloads = java.util.concurrent.ConcurrentHashMap<String, String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): okhttp3.mockwebserver.MockResponse {
                val body = request.body.readUtf8()
                val model = Json.parseToJsonElement(body).jsonObject.getValue("model").jsonPrimitive.content
                payloads[model] = body
                if (model != models.first()) {
                    both.countDown()
                    if (!both.await(8, TimeUnit.SECONDS)) return RefuselessSse.answer("Serial comparison")
                }
                return RefuselessSse.answer("Reply from " + model, prompt = 700)
            }
        }
        val question = vm.page.value.rows.last()
        ui.onNodeWithText("Original question").performClick()
        action("Сравнить ответы").performClick()
        waitText("test-blue")
        ui.onNodeWithText("test-blue").performClick()
        ui.onNodeWithText("test-green").performClick()
        waitText("Сравнить ответы: 2")
        shot("02-compare")
        ui.onNodeWithText("Сравнить ответы: 2").performClick()
        waitText("Reply from test-blue")
        idle()
        assertEquals(0L, both.count)
        assertEquals(setOf("test-blue", "test-green"), payloads.keys.toSet())
        assertTrue(payloads.values.all { "Original question" in it && "Original answer" !in it && "Reply from" !in it })
        val replies = runBlocking { app.db.allMessages(chat).takeLast(2) }
        assertTrue(replies.all { it.state == "done" && it.parentId == question.id && it.ttftMs > 0 && it.promptTokens == 700 })
        val ledger = runBlocking { app.database.ledger().forChat(chat) }
        assertEquals(replies.map { it.id }.toSet(), ledger.map { it.messageId }.toSet())
        assertEquals(2, runBlocking { vm.spending(chat).total.requests })
        action("Следующая ветка").performClick()
        waitText("Reply from test-green")
        shot("03-branches")
        action("Сообщение").performTextInput("Keep going")
        action("Отправить").performClick()
        waitText("Reply from test-main")
        idle()
        val continued = payloads.getValue("test-main")
        assertTrue(continued.contains("Reply from test-green"))
        assertFalse(continued.contains("Reply from test-blue"))
    }

    @Test fun switchingProtocolAndAssistantInOneFrameNeverSendsToThePreviousAccount() {
        val local = Settings(id = "mock-local", model = "fixture-local", provider = "ollama",
            baseUrl = server.url("/").toString(), catalogLoaded = true, catalogVersion = CATALOG_VERSION,
            catalogAt = System.currentTimeMillis(), catalog = listOf(ModelOption("fixture-local", contextLength = 16_384)))
        val assistant = AssistantProfile("blue", "Blue", connectionId = "test-profile", modelId = "test-blue",
            instructions = "Only this assistant has the BlueMarker directive.", memoryMode = "off")
        runBlocking {
            app.settings.updateBook { it.copy(profiles = it.profiles + local, assistants = listOf(assistant)) }
            val previous = app.db.recent(chat, 2).first().first()
            app.db.checkpoint(previous.id, previous.text, "PrivateReasoning", "done")
            app.db.metrics(previous.id, 16, 50, 32768, app.settings.profiles.first().active.historyReplay("PrivateSignature"),
                previous.connectionId, previous.model)
        }
        ui.waitUntil(5_000) { vm.book.value?.assistants?.isNotEmpty() == true }
        server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/x-ndjson").setBody(
            """{"message":{"role":"assistant","content":"Local answer"},"done":true,"prompt_eval_count":800,"eval_count":3,"eval_duration":1200000000}""" + "\n"))
        ui.runOnIdle {
            vm.choose(local.model, local.id)
            vm.input.value = "Same frame"
            vm.send()
        }
        waitText("Local answer")
        idle()
        val localRequest = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/api/chat", localRequest.path)
        assertNull(localRequest.getHeader("Authorization"))
        val localBody = localRequest.body.readUtf8()
        assertTrue(localBody.contains("Original answer") && localBody.contains("Same frame"))
        assertFalse(localBody.contains("PrivateReasoning"))
        assertFalse(localBody.contains("PrivateSignature"))
        assertFalse(localBody.contains("local-fixture"))
        val answer = runBlocking { app.db.recent(chat, 1).first().first() }
        assertEquals(local.id, answer.connectionId)
        assertEquals(1_200_000_000L, Usage.decode(answer.usage).evalDurationNs)
        server.enqueue(RefuselessSse.answer("Blue reply", prompt = 345))
        ui.runOnIdle {
            vm.chooseAssistant(assistant.id)
            vm.input.value = "Switch back"
            vm.send()
        }
        waitText("Blue reply")
        idle()
        val remote = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/v1/chat/completions", remote.path)
        val body = remote.body.readUtf8()
        assertTrue("test-blue" in body && "Local answer" in body && "BlueMarker" in body)
        assertFalse("PrivateSignature" in body || "PrivateReasoning" in body || "memory_search" in body)
        assertEquals(assistant.id, runBlocking { app.db.conversation(chat)?.assistantId })
        assertEquals(2, server.requestCount)
    }

    @Test fun stopDuringSelectionKeepsExactlyOneCopyOfTheUnsentOrCommittedQuestion() {
        val marker = "Keep this question across an immediate stop"
        server.enqueue(RefuselessSse.answer("If the request was committed"))
        ui.runOnIdle {
            vm.choose("test-blue")
            vm.input.value = marker
            vm.send()
            vm.stop()
        }
        idle()
        val all = runBlocking { app.db.allMessages(chat) }
        val stored = all.count { it.role == "user" && it.text == marker }
        val draft = if (vm.input.value == marker) 1 else 0
        assertEquals(1, stored + draft)
        assertTrue(all.none { it.state == "active" })
        assertTrue(server.requestCount <= stored)
        if (draft == 1) {
            action("Отправить").performClick()
            waitText("If the request was committed")
            idle()
            assertEquals(1, server.requestCount)
            assertEquals(1, runBlocking { app.db.allMessages(chat).count { it.role == "user" && it.text == marker } })
        }
    }

    @Test fun cancelledComparisonDoesNotLeaveAnActiveSiblingOrEatTheNextDraft() {
        // Hold both calls until cancellation, then let the fixture threads exit immediately. A timed
        // body delay can outlive MockWebServer.shutdown(), even though cancellation itself worked.
        val both = CountDownLatch(2)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): okhttp3.mockwebserver.MockResponse {
                if (both.count == 0L) return RefuselessSse.answer("Next successful reply")
                both.countDown()
                release.await(30, TimeUnit.SECONDS)
                return RefuselessSse.answer("This answer arrives too late")
            }
        }
        try {
            ui.runOnIdle { vm.compare(vm.page.value.rows.last(), models.drop(1).map { ModelRef("test-profile", it) }) }
            ui.waitUntil(15_000) { both.count == 0L }
            ui.runOnIdle {
                vm.input.value = "Keep this draft"
                vm.send()
                vm.choose("test-blue")
                vm.stop()
            }
            idle()
        } finally { release.countDown() }
        val all = runBlocking { app.db.allMessages(chat) }
        assertEquals(4, all.size)
        assertTrue(all.takeLast(2).all { it.state == "stopped" })
        assertEquals("Keep this draft", vm.input.value)
        assertEquals("test-main", vm.settings.value?.model)
        action("Отправить").performClick()
        waitText("Next successful reply")
        idle()
        assertEquals(3, server.requestCount)
        assertTrue(runBlocking { app.db.allMessages(chat).none { it.state == "active" } })
    }

    @Test fun siblingChangesRefreshTheVisibleControlsEvenIfTheCommittedLeafDoesNotMove() {
        val original = vm.page.value.rows.first().id
        fun forks() = ui.onAllNodesWithContentDescription("Следующая ветка").fetchSemanticsNodes().size
        assertEquals(0, forks())
        // Neither transaction below changes the committed leaf, so a leaf-only observer would miss both.
        val other = runBlocking {
            app.database.withTransaction {
                val reply = checkNotNull(app.db.retryBranch(chat, original, "test-blue", "test-profile"))
                app.db.checkpoint(reply, "Alternative in one transaction", "", "done")
                check(app.db.selectBranch(chat, original))
                reply
            }
        }
        assertEquals(original, runBlocking { app.db.conversation(chat)?.leafId })
        ui.waitUntil(10_000) { forks() == 1 }
        action("Следующая ветка").performClick()
        waitText("Alternative in one transaction")
        action("Предыдущая ветка").performClick()
        waitText("Original answer")
        runBlocking {
            app.database.withTransaction {
                check(app.db.selectBranch(chat, other))
                check(app.db.deleteBranch(chat, other))
            }
        }
        assertEquals(original, runBlocking { app.db.conversation(chat)?.leafId })
        ui.waitUntil(10_000) { forks() == 0 }
        assertEquals(listOf("Original question", "Original answer"), runBlocking { app.db.allMessages(chat).map { it.text } })
        assertEquals(0, server.requestCount)
    }

    @Test fun erasingABranchRequiresConfirmationAndDoesNotRemoveItsSibling() {
        val original = vm.page.value.rows.first().id
        val extra = runBlocking {
            val reply = checkNotNull(app.db.retryBranch(chat, original, "test-blue", "test-profile"))
            app.db.checkpoint(reply, "Disposable variation", "", "done")
            reply
        }
        waitText("Disposable variation")
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("Удалить ветку").fetchSemanticsNodes().isNotEmpty() }
        action("Удалить ветку").performClick()
        waitText("Удалить эту ветку?")
        ui.onNodeWithText("Отмена").performClick()
        assertNotNull(runBlocking { app.db.message(chat, extra) })
        action("Удалить ветку").performClick()
        waitText("Удалить эту ветку?")
        ui.onNodeWithText("Удалить").performClick()
        waitText("Original answer")
        val left = runBlocking { app.db.allMessages(chat) }
        assertEquals(2, left.size)
        assertEquals(original, left.last().id)
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("Удалить ветку").fetchSemanticsNodes().isEmpty() }
        assertEquals(0, server.requestCount)
    }

    @Test fun originalImagePromptsCannotAccidentallySubmitPaidChatRequests() {
        runBlocking {
            val reply = app.db.start(chat, "Image-only request", "picture", imageGeneration = true)
            app.db.checkpoint(reply, "", "", "done")
        }
        waitText("Image-only request")
        ui.onNodeWithText("Image-only request").performClick()
        action("Скопировать сообщение").assertExists()
        action("Изменить сообщение").assertDoesNotExist()
        action("Сравнить ответы").assertDoesNotExist()
        assertEquals(0, server.requestCount)
    }

    @Test fun globalSearchReopensTheArchivedSiblingContainingTheMatchedText() {
        val original = vm.page.value.rows.first().id
        runBlocking {
            val other = checkNotNull(app.db.retryBranch(chat, original, "test-blue", "test-profile"))
            app.db.checkpoint(other, "An unrelated variation", "", "done")
            app.db.archive(chat, true)
        }
        waitText("An unrelated variation")
        ui.onNodeWithText("Original answer").assertDoesNotExist()
        action("История чатов").performClick()
        action("Поиск по чатам").performClick()
        action("Найти чат").performTextInput("ORIGINAL answ")
        waitText("Original answer")
        ui.onNode(hasText("Original answer") and hasClickAction()).performClick()
        ui.waitUntil(10_000) { vm.page.value.rows.firstOrNull()?.id == original }
        waitText("Original answer")
        ui.onNodeWithText("An unrelated variation").assertDoesNotExist()
        assertTrue(runBlocking { app.db.conversation(chat)?.archived == true })
        assertEquals(0, server.requestCount)
    }

    @Test fun assistantFromModelSheetKeepsItsInstructionsWhenTheUserOverridesItsModel() {
        val assistant = AssistantProfile("guide", "Tutorial role", connectionId = "tutorial-account",
            modelId = "only-on-tutorial", instructions = "TutorialMarker", memoryMode = "off")
        runBlocking {
            app.settings.updateBook { book ->
                val tutorial = book.active.copy(id = "tutorial-account", name = "Tutorial service",
                    model = "only-on-tutorial", catalog = listOf(ModelOption("only-on-tutorial")))
                book.copy(profiles = book.profiles + tutorial, assistants = listOf(assistant))
            }
        }
        ui.waitUntil(10_000) { vm.book.value?.assistants?.contains(assistant) == true }
        fun openPicker() {
            action("Сообщение").performClick()
            ui.waitUntil(10_000) {
                ui.onAllNodesWithContentDescription("Модель и рассуждения").fetchSemanticsNodes().isNotEmpty()
            }
            action("Модель и рассуждения").performClick()
            waitText("Выбор модели")
        }
        openPicker()
        ui.onNodeWithText("Tutorial role").performScrollTo().performClick()
        ui.waitUntil(10_000) { vm.settings.value?.let { it.id == assistant.connectionId && it.model == assistant.modelId } == true }
        openPicker()
        ui.onNodeWithText("Другие модели").performScrollTo().performClick()
        waitText("Найти модель")
        ui.onNodeWithText("Найти модель").performTextInput("GREEN")
        waitText("test-green")
        ui.onNodeWithText("test-green").performClick()
        ui.waitUntil(10_000) { vm.settings.value?.let { it.id == "test-profile" && it.model == "test-green" } == true }
        server.enqueue(RefuselessSse.answer("Overridden"))
        action("Сообщение").performTextReplacement("Same role, different model")
        action("Отправить").performClick()
        waitText("Overridden")
        idle()
        val payload = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertTrue("test-green" in payload && "TutorialMarker" in payload && "Original answer" in payload)
        assertFalse("only-on-tutorial" in payload || "memory_search" in payload)
        val row = runBlocking { checkNotNull(app.db.conversation(chat)) }
        assertEquals("test-profile", row.connectionId)
        assertEquals("test-green", row.modelId)
        assertEquals(assistant.id, row.assistantId)
        assertEquals(1, server.requestCount)
    }

    @Test fun globalMemoryOffIsHonoredUntilExplicitlyEnabledForThisChat() {
        val memory = app.database.memory()
        val fact = "HandwrittenMemory" + UUID.randomUUID()
        runBlocking {
            memory.addFact(fact)
            app.settings.updateBook { it.copy(memory = it.memory.copy(enabled = false)) }
        }
        try {
            ui.waitUntil(10_000) { vm.book.value?.memory?.enabled == false }
            fun payload(answer: String): String {
                server.enqueue(RefuselessSse.answer(answer))
                action("Сообщение").performTextReplacement("Read my notes")
                action("Отправить").performClick()
                waitText(answer)
                idle()
                return checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
            }
            val off = payload("Disabled")
            assertFalse("memory_search" in off || fact in off)
            runBlocking { app.db.memoryMode(chat, "on") }
            ui.waitUntil(10_000) { vm.conversation.value?.memoryMode == "on" }
            val on = payload("Enabled")
            assertTrue("memory_search" in on && fact in on)
        } finally {
            runBlocking { memory.facts().first().firstOrNull { it.text == fact }?.let { memory.forget(it.id) } }
        }
    }

    @Test fun memoryOffRemovesDossierAndMemoryToolFromTheActualRequest() {
        val memory = app.database.memory()
        val fact = "Private marker " + UUID.randomUUID()
        runBlocking { memory.addFact(fact); app.db.memoryMode(chat, "off") }
        try {
            ui.waitUntil(5_000) { vm.conversation.value?.memoryMode == "off" }
            server.enqueue(RefuselessSse.answer("No memory"))
            action("Сообщение").performTextInput("What do you remember?")
            action("Отправить").performClick()
            waitText("No memory")
            idle()
            val payload = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
            assertTrue(payload.contains("What do you remember?"))
            assertFalse(payload.contains(fact))
            assertFalse(payload.contains("memory_search"))
            assertTrue(runBlocking { memory.batch(chat, 0).isEmpty() })
        } finally {
            runBlocking { memory.facts().first().firstOrNull { it.text == fact }?.let { memory.forget(it.id) } }
        }
    }

    @Test fun temporaryTurnNeverTouchesThePreviousChatAndIsRemovedWhenLeaving() {
        val previousRows = runBlocking { app.database.ledger().all().map { it.id }.toSet() }
        ui.runOnIdle {
            vm.newTemporary()
            vm.input.value = "Do not send too early"
            vm.send()
        }
        ui.waitUntil(10_000L) { vm.conversation.value?.temporary == true && vm.settings.value?.id == "test-profile" }
        val transient = vm.activeId.value
        temporaryId = transient
        assertNotEquals(chat, transient)
        assertEquals(0, server.requestCount)
        waitText("Временный чат")
        server.enqueue(RefuselessSse.answer("Private answer", prompt = 120))
        action("Сообщение").performTextReplacement("SessionOnlyMarker")
        action("Отправить").performClick()
        waitText("Private answer")
        idle()
        val body = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertTrue("SessionOnlyMarker" in body)
        assertFalse("Original question" in body || "Original answer" in body || "memory_search" in body)
        runBlocking {
            assertEquals(2, app.db.allMessages(chat).size)
            assertTrue(app.db.history().first().none { it.id == transient })
            assertTrue(app.db.searchText("sessiononlymarker*").isEmpty())
            assertTrue(app.db.expenses(transient).isEmpty())
            val charge = app.database.ledger().all().single {
                it.id !in previousRows && it.connectionId == "test-profile" && it.modelId == "test-main" && it.kind == "chat"
            }
            assertTrue(charge.chatId.isEmpty() && charge.messageId == null)
            assertTrue(charge.amount.cost > 0)
            assertTrue(SpendingLimits(dayUsd = charge.amount.cost).evaluate(listOf(charge), now = charge.at).blocked)
            assertTrue(app.database.memory().batch(transient, 0).isEmpty())
        }
        ui.runOnIdle { vm.select(chat) }
        waitText("Original answer")
        ui.waitUntil(5_000L) { runBlocking { app.db.conversation(transient) == null } }
        assertTrue(runBlocking { app.db.allMessages(transient).isEmpty() })
    }

    @Test fun replyDetailsUseLastRoundOccupancyAndNativeEvaluationSpeed() {
        val reply = vm.page.value.rows.first().id
        val amount = Usage(requests = 1, exact = 1, input = 8_350, output = 30, charged = .01,
            evalCount = 30, evalDurationNs = 2_000_000_000L)
        val title = Usage(requests = 1, exact = 1, input = 991, output = 49, charged = .005,
            evalCount = 49, evalDurationNs = 825_000_000L)
        samples += UsageEntry(connectionId = "test-profile", modelId = "test-main", chatId = chat,
            messageId = reply, kind = "tool", priceSource = "provider", usage = amount.encode())
        samples += UsageEntry(connectionId = "test-profile", modelId = "test-blue", chatId = chat,
            messageId = reply, kind = "title", priceSource = "provider", usage = title.encode())
        runBlocking {
            app.db.setPrompt(reply, 3_000, 2_000)
            app.db.metrics(reply, 225, 5_000, 10_000, "", "test-profile", "test-main")
            app.db.addUsage(reply, amount + title)
            app.database.ledger().addAll(samples)
        }
        waitText("Контекст заполнен на 83%")
        ui.onNodeWithText("Контекст заполнен на 83%").performClick()
        waitText("Подробности ответа")
        waitText("83%")
        waitText("225 мс")
        waitText("5000 мс")
        waitText("15.0 токенов/с")
        waitText("Всего с фоновыми запросами и поиском")
        waitText("8350")
        waitText("30")
        ui.onNodeWithText("Скорость").performScrollTo()
        shot("04-details")
        assertEquals(0, server.requestCount)
    }

    @Test fun spendingPageShowsExactAndEstimatedAmountsByAccountModelChatAndKind() {
        val other = UUID.randomUUID().toString()
        val a = Usage(requests = 1, input = 83_021, output = 154, cached = 20, reasoning = 5, charged = .3125, exact = 1)
        val b = Usage(requests = 1, input = 85_043, output = 197, estimated = .0625, guessed = 1)
        samples += UsageEntry(connectionId = "qa-one", modelId = "Metered alpha", chatId = chat,
            kind = "tool", priceSource = "provider", usage = a.encode())
        samples += UsageEntry(connectionId = "qa-two", modelId = "Metered beta", chatId = other,
            kind = "probe", priceSource = "catalog", usage = b.encode())
        try {
            runBlocking {
                app.settings.updateBook { current ->
                    val main = current.active
                    current.copy(profiles = current.profiles + listOf(
                        main.copy(id = "qa-one", name = "Metered first", apiKey = ""),
                        main.copy(id = "qa-two", name = "Metered second", apiKey = "")))
                }
                app.db.rename(chat, "Metered original")
                val reply = app.db.start(other, "Metered sibling", "Metered beta")
                app.db.checkpoint(reply, "Sample receipt", "", "done")
                app.database.ledger().addAll(samples)
            }
            action("История чатов").performClick()
            action("Настройки").performClick()
            waitText("Расходы и лимиты")
            ui.onNodeWithText("Расходы и лимиты").performScrollTo().performClick()
            waitText("Metered first")
            waitText("Metered second")
            waitText("Списано: 0.3125 USD · оценка: ≈0 USD")
            waitText("Списано: 0 USD · оценка: ≈0.0625 USD")
            waitText("Запросов: 1 · вход: 83021 · выход: 154")
            waitText("Запросов: 1 · вход: 85043 · выход: 197")
            waitText("Кэш: 20 / 0 · рассуждения: 5")
            fun group(value: String, first: String, second: String) {
                ui.onNodeWithText("Группировать").performScrollTo().performClick()
                waitText(value)
                ui.onNodeWithText(value).performClick()
                waitText(first)
                waitText(second)
            }
            group("По моделям", "Metered alpha", "Metered beta")
            group("По чатам", "Metered original", "Metered sibling")
            group("По видам запросов", "Раунд инструментов", "Проверка модели")
            assertEquals(0, server.requestCount)
        } finally { runBlocking { app.db.delete(other) } }
    }

    @Test fun strictMonthlyBudgetCountsOutstandingRequestsAndReleasesUnchargedOnes() = runBlocking {
        val ledger = app.database.ledger()
        val current = ledger.since(SpendingPeriod.of(System.currentTimeMillis()).month)
        val spent = current.sumOf { it.amount.cost }
        app.settings.updateBook { it.copy(limits = SpendingLimits(monthUsd = spent + .075, strict = true)) }
        val model = ModelOption("fixture", priceIn = 5.0, priceOut = 45.0)
        val account = Settings(model = model.id, catalog = listOf(model))
        val first = RequestBilling.before(account, 1000, 1000, "chat")
        try {
            assertTrue(first > 0L)
            // A second, independent request (e.g. an image) must see the first reservation.
            val rejected = runCatching {
                val unexpected = RequestBilling.reserveMedia(.05)
                RequestBilling.cancel(unexpected)
            }.exceptionOrNull()
            assertEquals("local_spending_limit", (rejected as? dev.kento.data.net.ProviderIssue)?.code)
        } finally { RequestBilling.report(account, Usage(), "chat", first) }
        val second = RequestBilling.reserveMedia(.05)
        try { assertTrue(second > 0L) }
        finally { RequestBilling.cancel(second) }
        assertEquals(0, server.requestCount)
        assertEquals(current.map { it.id }.toSet(), ledger.since(SpendingPeriod.of(System.currentTimeMillis()).month).map { it.id }.toSet())
    }

    @Test fun dailyLimitBlocksUntilOneUseApprovalAndStrictModeNeverSends() {
        val limit = SpendingLimits(dayUsd = .0000001)
        runBlocking { app.settings.updateBook { it.copy(limits = limit) } }
        ui.waitUntil(5_000) { vm.book.value?.limits == limit }
        server.enqueue(RefuselessSse.answer("Approved once", prompt = 400))
        action("Сообщение").performTextInput("One")
        action("Отправить").performClick()
        waitText("Отправить всё равно")
        assertEquals(0, server.requestCount)
        ui.onNodeWithText("Отправить всё равно").performClick()
        waitText("Approved once")
        idle()
        assertEquals(1, server.requestCount)
        action("Сообщение").performTextInput("Two")
        action("Отправить").performClick()
        waitText("Отправить всё равно")
        assertEquals(1, server.requestCount)
        ui.onNodeWithText("Отмена").performClick()
        idle()
        runBlocking { app.settings.updateBook { it.copy(limits = limit.copy(strict = true)) } }
        ui.waitUntil(5_000) { vm.book.value?.limits?.strict == true }
        val count = vm.page.value.rows.size
        action("Сообщение").performTextInput("Three")
        action("Отправить").performClick()
        ui.waitUntil(10_000L) { vm.page.value.rows.size > count && vm.page.value.rows.first().state == "failed" }
        idle()
        ui.onNodeWithText("Отправить всё равно").assertDoesNotExist()
        assertEquals(1, server.requestCount)
    }
}
