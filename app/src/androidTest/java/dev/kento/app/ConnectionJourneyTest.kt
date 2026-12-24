package dev.kento.app

import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import dev.kento.data.settings.*
import dev.kento.feature.chat.ChatViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.TimeUnit

/** No real account or password. All network requests in these journeys terminate at loopback. */
class ConnectionJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private lateinit var previous: ProfileBook
    private lateinit var chat: ChatViewModel
    private var beforeBase: String? = null

    @Before fun start() {
        previous = runBlocking { app.settings.profiles.first() }
        beforeBase = app.apiBase
        ui.waitUntil(20_000) { ui.onAllNodesWithContentDescription("История чатов").fetchSemanticsNodes().isNotEmpty() }
        chat = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { chat.ready.value }
        runBlocking { app.settings.updateBook { ProfileBook() } }
        ui.runOnIdle { chat.newChat() }
    }

    @After fun restore() {
        if (::previous.isInitialized) runBlocking { app.settings.updateBook { previous } }
        app.apiBase = beforeBase
    }
    private fun book() = runBlocking { app.settings.profiles.first() }
    private fun waitText(value: String) = ui.waitUntil(12_000) { ui.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
    private fun settings() {
        ui.onNodeWithContentDescription("История чатов").performClick()
        ui.onNodeWithContentDescription("Настройки").performClick()
        waitText("Поиск в настройках")
    }

    @Test fun disconnectedNoticeOpensConnectionsAndBackKeepsDraft() {
        val draft = "Локальный черновик"
        ui.onNodeWithContentDescription("Сообщение").performTextReplacement(draft)
        waitText("Подключите провайдера")
        ui.onNodeWithText("Подключите провайдера").performClick()
        waitText("Добавить подключение")
        ui.onNodeWithContentDescription("Назад").performClick()
        ui.waitUntil(12_000) { ui.onAllNodesWithContentDescription("Сообщение").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(draft, chat.input.value)
    }

    @Test fun customConnectionAndRoleStayBoundToTheConfirmedOrigin() {
        MockWebServer().use { server ->
            server.start()
            settings()
            ui.onNodeWithContentDescription("Подключение").performClick()
            waitText("Добавить подключение")
            ui.onNodeWithText("Добавить подключение").performClick()
            waitText("Найти провайдера")
            ui.onNodeWithText("Найти провайдера").performTextReplacement("custom")
            ui.onNode(hasText("Свой адрес") and hasClickAction()).performScrollTo().performClick()
            waitText("Base URL")
            ui.onNodeWithText("Base URL").performScrollTo().performTextReplacement(server.url("/v1").toString())
            ui.onNodeWithText("API-ключ").performScrollTo().performTextReplacement("qa-custom-only")
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"alpha-custom","context_length":4096}]}"""))
            ui.onNodeWithText("Проверить подключение").performScrollTo().performClick()
            ui.waitUntil(15_000) { book().active.catalog.any { it.id == "alpha-custom" } }
            val request = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            assertEquals("/v1/models", request.path)
            assertEquals("Bearer qa-custom-only", request.getHeader("Authorization"))
            ui.onNodeWithText("Основная модель").performScrollTo().performClick()
            waitText("Модель или её ID")
            ui.onNode(hasText("alpha-custom") and hasClickAction()).performScrollTo().performClick()
            ui.onNodeWithText("Сохранить").performClick()
            ui.waitUntil(10_000) { book().forRole("chat")?.model == "alpha-custom" }
            assertEquals(2, book().profiles.size)
            assertTrue(book().profiles.first().apiKey.isEmpty())
            ui.onNodeWithText("Base URL").performScrollTo().performTextReplacement("https://new.example.invalid/v1")
            ui.waitUntil(10_000) { book().active.apiKey.isBlank() && book().active.catalog.isEmpty() }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun slashTemplateInsertsValuesWithoutSending() {
        val example = PromptTemplate("p", "Шаблон QA", "Объясни: {{тема}}, пример: {{пример}}")
        runBlocking { app.settings.updateBook { it.copy(prompts = listOf(example)) } }
        ui.waitUntil(10_000) { chat.book.value?.prompts?.size == 1 }
        ui.onNodeWithContentDescription("Сообщение").performTextReplacement("/Шаб")
        waitText("Шаблон QA")
        ui.onNodeWithText("Шаблон QA").performClick()
        ui.onNodeWithText("тема").performTextReplacement("свет")
        ui.onNodeWithText("пример").performTextReplacement("OLED")
        ui.onNodeWithText("Вставить").performClick()
        ui.waitUntil(10_000) { chat.input.value == "Объясни: свет, пример: OLED" }
        assertFalse(chat.sending.value)
    }

    @Test fun privacyControlsRequireTwoSeparateConfirmationsAndRespectCancellation() {
        settings()
        ui.onNodeWithText("Конфиденциальность").performScrollTo().performClick()
        waitText("Запретить снимки экрана")
        ui.onNode(hasText("Запретить снимки экрана") and isToggleable()).performClick()
        ui.waitUntil(10_000) { book().privacy.secure }
        ui.waitUntil(10_000) { ui.activity.window.attributes.flags and FLAG_SECURE != 0 }
        ui.onNodeWithText("Удалить все данные").performScrollTo().performClick()
        waitText("Удалить все данные?")
        ui.onNodeWithText("Удалить навсегда").assertDoesNotExist()
        ui.onNodeWithText("Продолжить").performClick()
        waitText("Подтвердить окончательное удаление?")
        ui.onNodeWithText("Отмена").performClick()
        assertTrue(book().privacy.secure)
        ui.onNode(hasText("Запретить снимки экрана") and isToggleable()).performScrollTo().performClick()
        ui.waitUntil(10_000) { !book().privacy.secure }
        ui.waitUntil(10_000) { ui.activity.window.attributes.flags and FLAG_SECURE == 0 }
    }

    @Test fun spendingLimitsAndUpdateDefaultsAreSavedWithoutNetworkAccess() {
        settings()
        ui.onNodeWithText("Расходы и лимиты").performScrollTo().performClick()
        waitText("За день")
        ui.onNodeWithText("За день").performScrollTo().performTextReplacement("1,23")
        ui.onNodeWithText("За месяц").performScrollTo().performTextReplacement("12")
        ui.onNode(hasText("Строгий лимит") and isToggleable()).performScrollTo().performClick()
        ui.waitUntil(12_000) { book().limits.let { it.dayUsd == 1.23 && it.monthUsd == 12.0 && it.strict } }
        ui.onNodeWithContentDescription("Назад").performClick()
        waitText("Поиск в настройках")
        ui.onNodeWithText("О приложении").performScrollTo().performClick()
        waitText("Проверять раз в неделю")
        ui.onNode(hasText("Проверять раз в неделю") and isToggleable()).assertIsOff()
        assertFalse(book().weeklyUpdates)
        // Check the actual WorkManager schedule. The delayed job never contacts a live server in this test.
        val scheduler = androidx.work.WorkManager.getInstance(app)
        fun pending() = scheduler.getWorkInfosForUniqueWork("kento-release-weekly")
            .get(5, TimeUnit.SECONDS).filterNot { it.state.isFinished }
        val toggle = ui.onNode(hasText("Проверять раз в неделю") and isToggleable())
        toggle.performScrollTo().performClick()
        ui.waitUntil(15_000) { book().weeklyUpdates && pending().size == 1 }
        val scheduled = pending().single()
        assertEquals(TimeUnit.DAYS.toMillis(7), scheduled.initialDelayMillis)
        assertEquals(TimeUnit.DAYS.toMillis(7), scheduled.periodicityInfo?.repeatIntervalMillis)
        assertEquals(0, scheduled.runAttemptCount)
        toggle.performClick()
        ui.waitUntil(15_000) { !book().weeklyUpdates && pending().isEmpty() }
    }

    @Test fun roleSpecificPrivacyLabelsChangeWithoutExposingSecrets() {
        val first = Settings(id = "chat", provider = "custom", baseUrl = "https://chat.example.invalid/v1",
            name = "QA chat", model = "alpha", apiKey = "synthetic-private-chat", catalogLoaded = true,
            catalogVersion = CATALOG_VERSION, catalogAt = System.currentTimeMillis())
        val second = Settings(id = "other", provider = "custom", baseUrl = "https://audio.example.invalid/v1",
            name = "QA speech", apiKey = "synthetic-private-voice")
        val initial = ProfileBook(profiles = listOf(first, second), activeId = first.id)
            .withRole("chat", first.id, "alpha").withRole("tts", second.id, "speaker")
        runBlocking { app.settings.updateBook { initial } }
        settings()
        ui.onNodeWithText("Конфиденциальность").performScrollTo().performClick()
        waitText("QA speech")
        ui.onNodeWithText("QA speech").performScrollTo().performClick()
        val speech = "Озвучка: текст выбранного ответа."
        val message = "Чат: сообщения, инструкции и выбранные вложения."
        waitText(speech)
        ui.onNodeWithText(speech).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(message, substring = true).assertDoesNotExist()
        ui.onNodeWithText("QA chat").performScrollTo().performClick()
        ui.onNodeWithText(message, substring = true).performScrollTo().assertIsDisplayed()
        ui.onAllNodesWithText("synthetic-private", substring = true, useUnmergedTree = true).assertCountEquals(0)
        assertEquals("other", book().forRole("tts")?.id)
    }

    @Test fun cancellingAnExplicitModelCheckDoesNotSendAnyProbe() {
        MockWebServer().use { server ->
            server.start()
            val account = Settings(id = "probe-account", provider = "custom", baseUrl = server.url("/v1").toString(),
                name = "QA protocol", model = "demo", apiKey = "local-fixture", catalogLoaded = true,
                catalog = listOf(ModelOption("demo", tools = false, vision = false, priceIn = 0.0, priceOut = 0.0)),
                catalogAt = System.currentTimeMillis(), catalogVersion = CATALOG_VERSION)
            app.apiBase = account.baseUrl
            runBlocking { app.settings.updateBook { ProfileBook(profiles = listOf(account), activeId = account.id) } }
            settings()
            ui.onNodeWithText("Для продвинутых").performScrollTo().performClick()
            waitText("Совместимость")
            ui.onNodeWithText("Совместимость").performScrollTo().performClick()
            waitText("Проверить модель")
            assertEquals(0, server.requestCount)
            ui.onNodeWithText("Проверить модель").performScrollTo().performClick()
            waitText("Отправить тестовый запрос?")
            ui.onNodeWithText("Проба отправит короткий тест", substring = true).assertIsDisplayed()
            assertEquals(0, server.requestCount)
            ui.onNodeWithText("Отмена").performClick()
            ui.waitForIdle()
            assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS))
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun advancedReportAndModelOverrideCanBeResetOnDevice() {
        val option = ModelOption("qwen3-qa", contextLength = 16_384, tools = true, source = "fixture-directory")
        val account = Settings(id = "manual", provider = "custom", baseUrl = "https://model.example.invalid/v1",
            name = "QA manual", model = option.id, catalog = listOf(option), catalogLoaded = true,
            catalogAt = System.currentTimeMillis(), catalogVersion = CATALOG_VERSION)
        runBlocking { app.settings.updateBook { ProfileBook(profiles = listOf(account), activeId = account.id) } }
        settings()
        ui.onNodeWithText("Для продвинутых").performScrollTo().performClick()
        waitText("Совместимость")
        ui.onNodeWithText("Совместимость").performScrollTo().performClick()
        waitText("Поделиться отчётом")
        ui.onNodeWithText("model.example.invalid", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Ручная настройка").performScrollTo().performClick()
        waitText("Автонастройка по ответам сервера")
        ui.onNode(hasText("Автонастройка по ответам сервера") and isToggleable()).performScrollTo().performClick()
        ui.onNodeWithText("Сохранить").performClick()
        ui.waitUntil(12_000) { !book().active.compatibility.autoTune }
        ui.onNodeWithText("Сбросить к автоматике").performScrollTo().performClick()
        ui.waitUntil(12_000) { book().active.compatibility.autoTune }
        ui.onNodeWithText("Совместимость").performScrollTo().performClick()
        ui.onNodeWithText("Возможности модели").performScrollTo().performClick()
        waitText("Окно контекста")
        ui.onNodeWithText("Окно контекста").performScrollTo().performTextReplacement("4096")
        ui.onNodeWithText("Применить к модели").performScrollTo().performClick()
        ui.waitUntil(12_000) { book().active.overrides[option.id]?.contextLength == 4096 }
        ui.onNodeWithText("Сбросить возможности модели").performScrollTo().performClick()
        ui.waitUntil(12_000) { book().active.overrides.isEmpty() }
        assertEquals(account.baseUrl, book().active.baseUrl)
    }
}
