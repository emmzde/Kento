package dev.kento.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** The full chat list: select several chats and delete them in one go, with a confirmation and a cancel. */
class RecentsSelectionTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    // Semantics alone cannot detect a stale RenderEffect. Measure the sharpest horizontal
    // edge of the greeting, away from the status bar, navigation buttons and menu footer.
    private fun greetingContrast(): Int {
        val shot = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            val row = IntArray(shot.width / 2)
            var contrast = 0
            for (y in shot.height * 2 / 5 until shot.height * 3 / 5) {
                shot.getPixels(row, 0, row.size, shot.width / 4, y, row.size, 1)
                for (x in 1 until row.size) {
                    contrast = maxOf(contrast, kotlin.math.abs((row[x] and 255) - (row[x - 1] and 255)))
                }
            }
            return contrast
        } finally { shot.recycle() }
    }

    private fun sharpChat(): Int {
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Чем занимаетесь?").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
        var baseline = 0
        ui.waitUntil(2_000) {
            baseline = greetingContrast()
            baseline > 100
        }
        return baseline
    }

    private fun assertSharpFrame(baseline: Int) {
        // The gesture or test clock is held still. Let the device compositor present that frame.
        ui.waitForIdle()
        ui.waitUntil(2_000) { greetingContrast() > baseline / 2 }
    }

    @Test fun homeRestoresSharpChatWhileTheMenuIsStillFading() {
        val sharp = sharpChat()
        ui.onNodeWithContentDescription("История чатов").performClick()
        ui.onNodeWithContentDescription("Настройки").performClick()
        ui.onNodeWithContentDescription("Назад").performClick()
        ui.onNodeWithText("Главная").assertIsDisplayed()
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithText("Главная").performClick()
            repeat(12) { ui.mainClock.advanceTimeByFrame() }
            ui.onNodeWithText("Главная").assertExists()
            assertSharpFrame(sharp)
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.onNodeWithContentDescription("История чатов").assertIsDisplayed()
    }

    @Test fun chatIsSharpBeforeTheHistorySwipeEndsEvenAfterReversing() {
        val sharp = sharpChat()
        ui.onNodeWithContentDescription("История чатов").performClick()
        ui.onNodeWithText("Главная").assertIsDisplayed()
        ui.onRoot().performTouchInput {
            down(Offset(width * .95f, centerY))
            moveTo(Offset(width * .06f, centerY), 200)
        }
        try {
            assertSharpFrame(sharp)
            ui.onRoot().performTouchInput {
                moveTo(Offset(width * .85f, centerY), 80)
                moveTo(Offset(width * .06f, centerY), 80)
            }
            assertSharpFrame(sharp)
        } finally {
            ui.onRoot().performTouchInput { up() }
        }
        ui.onNodeWithContentDescription("История чатов").assertIsDisplayed()
    }

    @Test fun selectsSeveralChatsAndDeletesThemTogether() {
        val app = ApplicationProvider.getApplicationContext<TestApp>()
        val tag = UUID.randomUUID().toString().take(6)
        val titles = listOf("Пакет $tag один", "Пакет $tag два", "Пакет $tag три")
        val ids = titles.map { title ->
            UUID.randomUUID().toString().also { id -> runBlocking { app.db.start(id, title, "m").let { app.db.endActive(it, "done") } } }
        }
        try {
            ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("История чатов").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithContentDescription("История чатов").performClick()
            ui.onNodeWithText("Показать все").performClick()
            ui.onNodeWithText("Выбрать").performClick()
            ui.onNodeWithText("Выберите чаты").assertExists()
            ui.onNodeWithText(titles[0]).performClick()
            ui.onNodeWithText(titles[2]).performClick()
            ui.onNodeWithText("Выбрано: 2").assertExists()
            // Tapping a chosen chat again takes it out of the selection.
            ui.onNodeWithText(titles[2]).performClick()
            ui.onNodeWithText("Выбрано: 1").assertExists()
            ui.onNodeWithText(titles[2]).performClick()

            ui.onNodeWithContentDescription("Удалить выбранные чаты").performClick()
            ui.onNodeWithText("Удалить чаты: 2?").assertExists()
            ui.onNodeWithText("Отмена").performClick()
            assertEquals(3, runBlocking { app.db.history().first().count { it.id in ids } })

            ui.onNodeWithContentDescription("Удалить выбранные чаты").performClick()
            ui.onNodeWithText("Удалить").performClick()
            ui.waitUntil(10_000) { runBlocking { app.db.history().first().count { it.id in ids } == 1 } }
            assertEquals(titles[1], runBlocking { app.db.history().first().single { it.id in ids }.title })
            // Deleting leaves selection mode.
            ui.onNodeWithText("Чаты").assertExists()
        } finally {
            runBlocking { ids.forEach { app.db.delete(it) } }
        }
    }

    @Test fun longPressInTheSidePanelDeletesAChat() {
        val app = ApplicationProvider.getApplicationContext<TestApp>()
        val title = "Панель " + UUID.randomUUID().toString().take(6)
        val id = UUID.randomUUID().toString()
        runBlocking { app.db.endActive(app.db.start(id, title, "m"), "done") }
        try {
            ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("История чатов").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithContentDescription("История чатов").performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(title).performTouchInput { longClick() }
            ui.onNodeWithText("Удалить чат").performClick()
            ui.onNodeWithText("Удалить").performClick()
            ui.waitUntil(10_000) { runBlocking { app.db.history().first().none { it.id == id } } }
        } finally { runBlocking { app.db.delete(id) } }
    }
}
