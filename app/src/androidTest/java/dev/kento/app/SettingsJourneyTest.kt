package dev.kento.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.lifecycle.ViewModelProvider
import dev.kento.feature.settings.SettingsEditor
import dev.kento.data.settings.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SettingsJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private fun text(value: String) = ui.onNodeWithText(value)
    private fun show(value: String) = text(value).performScrollTo()
    private fun awaitText(value: String) {
        ui.waitUntil(10000) { ui.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openSettings(): SettingsEditor {
        ui.onNodeWithContentDescription("История чатов").performClick()
        ui.onNodeWithContentDescription("Настройки").performClick()
        awaitText("Поиск в настройках")
        return ui.runOnIdle { ViewModelProvider(ui.activity)[SettingsEditor::class.java] }
    }

    /** Synchronize with both the editor and the durable write before leaving a field. A visible
     * Compose node can otherwise still be covered by the system keyboard when the tap lands. */
    private fun finishField(editor: SettingsEditor, saved: (ProfileBook) -> Boolean) {
        ui.waitUntil(15_000) {
            editor.book.value?.let(saved) == true && runBlocking { saved(app.settings.profiles.first()) }
        }
        ui.runOnUiThread {
            ui.activity.currentFocus?.clearFocus()
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                ui.activity.window.insetsController?.hide(android.view.WindowInsets.Type.ime())
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            ui.waitUntil(10_000) {
                ui.runOnUiThread {
                    ui.activity.window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == false
                }
            }
        }
        ui.waitForIdle()
    }

    @Test fun keyCheckAndSearchProbeKeepOneConnection() {
        val old = runBlocking { app.settings.profiles.first() }
        val previousBase = app.apiBase
        MockWebServer().use { server ->
            app.apiBase = server.url("/v1").toString()
            val original = Settings(apiKey = "abl_first-qa", catalog = listOf(ModelOption("cached-one")), catalogLoaded = true,
                catalogVersion = CATALOG_VERSION, catalogAt = System.currentTimeMillis()).select("cached-one")
            try {
                runBlocking { app.settings.updateBook { ProfileBook(listOf(original), original.id) } }
                val editor = openSettings()
                ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("Подключение").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithContentDescription("Подключение").performClick()
                awaitText("API-ключ")
                text("Base URL").assertDoesNotExist()
                show("API-ключ").performTextReplacement("abl_second-qa")
                finishField(editor) { it.active.apiKey == "abl_second-qa" }
                server.enqueue(MockResponse().setBody("""{"object":"list","data":[{"id":"glm-5.3-flash-abliterated","abliterated":true,
                    "reasoning_efforts":["low","high","max"],"reasoning_default":"low"}]}"""))
                server.enqueue(MockResponse().setBody("""{"object":"credits","balance":5,"reserved":0,"available":4.5,"key_spent":0.5,"unit":"usd"}"""))
                show("Проверить подключение").assertIsDisplayed().performClick()
                ui.waitUntil(16_000) {
                    server.requestCount >= 2 && !editor.checking.value && !editor.message.value?.text.isNullOrBlank()
                }
                val expected = "Каталог доступен · моделей: 1 · доступно $4.50"
                assertTrue("Unexpected connection status after ${server.requestCount} requests", editor.message.value?.text == expected)
                awaitText(expected)
                assertEquals(2, server.requestCount)
                val models = checkNotNull(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS))
                val credits = checkNotNull(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("/v1/models", models.path)
                assertEquals("/v1/credits", credits.path)
                assertTrue("Unexpected authentication header", credits.getHeader("Authorization") == "Bearer abl_second-qa")
                ui.waitUntil(12_000) { runBlocking {
                    app.settings.profiles.first().active.catalog.any { it.id == "glm-5.3-flash-abliterated" }
                } }
                val saved = runBlocking { SettingsStore(app).profiles.first() }
                assertEquals(1, saved.profiles.size)
                assertEquals(original.id, saved.activeId)
                assertTrue("Changed credential was not persisted", saved.active.apiKey == "abl_second-qa")
                assertEquals(listOf("glm-5.3-flash-abliterated", "cached-one"), saved.active.modelIds())
            } finally {
                app.apiBase = previousBase
                runBlocking { app.settings.updateBook { old } }
            }
        }
    }

    @Test fun searxProbeRejectsHtmlAcceptsJsonAndKeepsOneConnection() {
        val old = runBlocking { app.settings.profiles.first() }
        val original = Settings(model = "search-fixture", apiKey = "abl_search-qa",
            catalog = listOf(ModelOption("search-fixture")), catalogLoaded = true,
            catalogVersion = CATALOG_VERSION, catalogAt = System.currentTimeMillis())
        try {
            runBlocking { app.settings.updateBook { ProfileBook(listOf(original), original.id) } }
            val editor = openSettings()
            awaitText("Веб-поиск")
            show("Веб-поиск").performClick()
            awaitText("Поисковик")
            show("Поисковик").performClick()
            text("SearXNG").performClick()
            // An independent server keeps account refreshes out of the search reply queue.
            MockWebServer().use { search ->
                val address = search.url("/").toString()
                show("Адрес инстанса SearXNG").performTextReplacement(address)
                finishField(editor) { it.web.engine == "SearXNG" && it.web.instance == address }
                fun checkInstance(expected: String, count: Int) {
                    val previous = editor.probe.value
                    show("Проверить инстанс").assertIsDisplayed().performClick()
                    ui.waitUntil(16_000) {
                        val state = editor.probe.value
                        search.requestCount >= count && state != previous && state.isNotEmpty() && !state.startsWith("Проверяем")
                    }
                    assertEquals(expected, editor.probe.value)
                    awaitText(expected)
                    assertEquals(count, search.requestCount)
                    val probe = checkNotNull(search.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals("/search", probe.requestUrl!!.encodedPath)
                    assertEquals("json", probe.requestUrl!!.queryParameter("format"))
                    assertEquals("Kento/1.0 (Android)", probe.getHeader("User-Agent"))
                    assertTrue("Search included a model credential", probe.getHeader("Authorization") == null)
                }
                search.enqueue(MockResponse().setBody("<html>challenge</html>"))
                checkInstance("Сервер не вернул JSON со списком results. Возможно, включена проверка браузера", 1)
                search.enqueue(MockResponse().setBody("""{"results":[]}"""))
                checkInstance("JSON доступен · результатов: 0", 2)
                text("Сохранить").assertDoesNotExist()
                val saved = runBlocking { SettingsStore(app).profiles.first() }
                assertEquals(1, saved.profiles.size)
                assertEquals(original.id, saved.activeId)
                assertEquals(original.model, saved.active.model)
                assertTrue("Search changed the connection", saved.active.apiKey == original.apiKey)
                assertTrue("Search instance not saved", saved.web.instance == address)
            }
        } finally {
            runBlocking { app.settings.updateBook { old } }
        }
    }

    @Test fun searchAndTogglePersistWithoutConfirmation() {
        val previous = runBlocking { app.settings.profiles.first() }
        try {
            ui.onNodeWithContentDescription("История чатов").performClick()
            ui.onNodeWithContentDescription("Настройки").performClick()
            awaitText("Поиск в настройках")
            text("Поиск в настройках").performTextInput("факты")
            text("Изображения").assertDoesNotExist()
            text("Память").performClick()
            awaitText("Запоминать факты")
            text("Сохранить").assertDoesNotExist()
            val toggle = ui.onNode(hasText("Память") and isToggleable())
            toggle.performClick()
            ui.waitUntil(10000) {
                runBlocking { app.settings.profiles.first().memory.enabled != previous.memory.enabled }
            }
            toggle.performClick()
            toggle.performClick()
            ui.onNodeWithContentDescription("Назад").performClick()
            ui.activityRule.scenario.recreate()
            awaitText("Память")
            text("Память").performClick()
            awaitText("Запоминать факты")
            if (previous.memory.enabled) toggle.assertIsOff() else toggle.assertIsOn()
            assertEquals(!previous.memory.enabled, runBlocking { SettingsStore(app).profiles.first().memory.enabled })
        } finally {
            runBlocking { app.settings.updateBook { previous } }
        }
    }

    @Test fun dossierRequiresConfirmationAndRetainsEdits() {
        ui.onNodeWithContentDescription("История чатов").performClick()
        awaitText("Досье")
        text("Досье").performClick()
        ui.onNodeWithContentDescription("Добавить факт").performClick()
        text("Факт").performTextInput("Тест ручного факта")
        text("Сохранить").performClick()
        awaitText("Тест ручного факта")
        text("Найти факт").performTextReplacement("ФАК РУЧН")
        text("Тест ручного факта").assertExists()
        text("Найти факт").performTextReplacement("несуществующий")
        awaitText("Совпадений нет")
        text("Тест ручного факта").assertDoesNotExist()
        text("Найти факт").performTextReplacement("")
        text("Изменить").performClick()
        text("Факт").performTextReplacement("Исправленный факт")
        text("Сохранить").performClick()
        awaitText("Исправленный факт")
        ui.onNodeWithContentDescription("Удалить факт").performClick()
        text("Отмена").performClick()
        text("Исправленный факт").assertExists()
        ui.onNodeWithContentDescription("Удалить факт").performClick()
        text("Удалить").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithText("Исправленный факт").fetchSemanticsNodes().isEmpty() }
    }
}
