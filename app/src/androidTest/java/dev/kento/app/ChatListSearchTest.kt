package dev.kento.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import dev.kento.feature.chat.ChatViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** The search over all chats: titles at once, message text a moment after typing stops, through the real FTS index. */
class ChatListSearchTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private val mark = "маяк" + UUID.randomUUID().toString().filter(Char::isLetterOrDigit).take(8)
    private val chat = UUID.randomUUID().toString()
    private val grown = UUID.randomUUID().toString()

    @Before fun seed() {
        val vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value }
        runBlocking {
            val reply = app.db.start(chat, "Прогулка по берегу", "m")
            app.db.checkpoint(reply, "**Смотритель** открывает `$mark` в 09:40, 100% вовремя (см. a_b).", "", "done")
            // Every letter here is longer in lower case, which used to throw while the excerpt was cut.
            app.db.checkpoint(app.db.start(grown, "Длинное слово", "m"), "İ".repeat(300) + "-" + mark, "", "done")
        }
        ui.onNodeWithContentDescription("История чатов").performClick()
        ui.onNodeWithContentDescription("Поиск по чатам").performClick()
    }

    @After fun clean() = runBlocking { app.db.deleteAll(listOf(chat, grown)) }

    private fun type(query: String) = ui.onNodeWithContentDescription("Найти чат").performTextReplacement(query)
    private fun shown(text: String) = ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun anyQueryIsSafeAndTheLastOneWins() {
        val odd = listOf("", "   ", "\"", "*", "'", "%", "_", "\\", "NEAR/2 \"", "text:$mark", "a' OR 1=1 --", "()[]{}^$|?+", "👩‍🚀🎹",
            "\u202Eрейс\u0000", "ab ".repeat(3_000), "я".repeat(5_000), "İĞÜŞ")
        for (query in odd) {
            type(query)
            ui.waitForIdle()
        }
        // Long enough for a stale lookup of an earlier query to land, if one could.
        for (query in odd.takeLast(4) + "нет такого слова") { type(query); Thread.sleep(320) }
        ui.waitUntil(10_000) { shown("Совпадений нет") }
        // A burst of edits without pauses, as fast typing does.
        for (end in 1..mark.length) type(mark.take(end))
        ui.waitUntil(10_000) { shown("Прогулка по берегу") && shown("Длинное слово") && shown("09:40") }
        type("")
        ui.waitUntil(10_000) { shown("Прогулка по берегу") && !shown("09:40") }
    }
}
