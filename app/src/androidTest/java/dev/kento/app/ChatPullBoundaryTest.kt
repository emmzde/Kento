package dev.kento.app

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.feature.chat.ChatViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Hold the real nested scroll *before* release. A test of the destination alone misses toolbar overdraw. */
class ChatPullBoundaryTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun deletingAllTextWhileEditingProtectsTheChatUntilCancel() {
        val app = ApplicationProvider.getApplicationContext<TestApp>()
        check(app.packageName == "dev.kento.app.qa")
        val vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value }
        val chat = UUID.randomUUID().toString()
        val marker = "QA: cancel empty edit"
        try {
            val message = runBlocking {
                val answer = app.db.start(chat, marker, "qa")
                app.db.checkpoint(answer, "A short reply.", "", "done")
                app.db.allMessages(chat).single { it.role == "user" }
            }
            ui.runOnIdle { vm.select(chat) }
            ui.waitUntil(15_000) { ui.onAllNodesWithText(marker).fetchSemanticsNodes().isNotEmpty() }
            ui.runOnIdle { vm.startEdit(message) }
            ui.onNodeWithContentDescription("Отменить изменение").assertExists()
            ui.runOnIdle { vm.input.value = "" }
            fun pull() {
                ui.waitForIdle()
                ui.onRoot().performTouchInput { swipeUp(startY = height * .68f, endY = height * .26f) }
                ui.waitForIdle()
            }
            pull()
            assertEquals(chat, vm.activeId.value)
            assertEquals(message.id, vm.editing.value)
            ui.onNodeWithContentDescription("Отменить изменение").performClick()
            ui.waitUntil(8_000) { vm.editing.value == 0L && vm.input.value.isEmpty() }
            pull()
            ui.waitUntil(10_000) { vm.activeId.value != chat }
            assertEquals(marker, runBlocking { app.db.allMessages(chat).single { it.role == "user" }.text })
        } finally { runBlocking { app.db.delete(chat) } }
    }

    @Test fun pullingPastTheLastMessageNeverPaintsOverTheToolbar() {
        val app = ApplicationProvider.getApplicationContext<TestApp>()
        check(app.packageName == "dev.kento.app.qa")
        val vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value }
        val chat = UUID.randomUUID().toString()
        val marker = List(5) { "MMMMMMMMMMMMMMMM" }.joinToString("\n")
        try {
            runBlocking {
                val answer = app.db.start(chat, marker, "qa")
                app.db.checkpoint(answer, "QA: pull to start a new chat", "", "done")
            }
            ui.runOnIdle { vm.select(chat) }
            ui.waitUntil(15_000) { ui.onAllNodesWithText(marker).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
            val toolbar = ui.onNodeWithContentDescription("История чатов").fetchSemanticsNode().boundsInWindow
            val composer = ui.onNodeWithContentDescription("Сообщение").fetchSemanticsNode().boundsInWindow
            val root = ui.onRoot()
            val width = root.fetchSemanticsNode().boundsInWindow.width
            val left = (width * .34f).roundToInt()
            val columns = (width * .27f).roundToInt()
            val top = toolbar.top.roundToInt()
            val stripHeight = toolbar.height.roundToInt()
            val travel = (105f * app.resources.displayMetrics.density).roundToInt()
            val instrument = InstrumentationRegistry.getInstrumentation()
            fun capture(name: String): Bitmap {
                ui.waitForIdle()
                val drawn = CountDownLatch(1)
                ui.runOnUiThread {
                    val view = ui.activity.window.decorView
                    check(view.hasWindowFocus())
                    view.postOnAnimation { view.postOnAnimation { drawn.countDown() } }
                }
                check(drawn.await(4, TimeUnit.SECONDS)) { "No frame during pull" }
                val screen = checkNotNull(instrument.uiAutomation.takeScreenshot())
                return try {
                    // Only the synthetic QA window between toolbar and composer, no system status area.
                    val image = Bitmap.createBitmap(screen, 0, top, width.roundToInt(), composer.bottom.roundToInt() - top)
                    val dir = File(app.getExternalFilesDir(null), "shots").apply { mkdirs() }
                    File(dir, "chats-pull-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    image
                } finally { screen.recycle() }
            }
            fun ink(frame: Bitmap, y: Int, x: Int = left): Int {
                val pixels = IntArray(columns * stripHeight)
                frame.getPixels(pixels, 0, columns, x, y, columns, stripHeight)
                return pixels.count { Color.red(it) > 165 && Color.green(it) > 165 && Color.blue(it) > 165 }
            }
            // The short answer is on the left, below both the toolbar and the right-aligned marker.
            // Use its position as an independent witness that the compositor *displayed* the pull.
            // A semantics update alone can finish before a software-rendered frame is presented.
            val answer = ui.onNodeWithText("QA: pull to start a new chat").fetchSemanticsNode().boundsInWindow
            val bodyY = answer.center.y.roundToInt() - top - stripHeight / 2
            val bodyX = (width * .04f).roundToInt()
            check(bodyY - travel >= stripHeight)
            // On a slow renderer the launch window can still cover the app: wait until the answer is on the screen.
            var rest = capture("rest")
            val opened = android.os.SystemClock.elapsedRealtime()
            while (ink(rest, bodyY, bodyX) <= ink(rest, bodyY - travel, bodyX) + columns &&
                android.os.SystemClock.elapsedRealtime() < opened + 20_000) {
                rest.recycle()
                rest = capture("rest")
            }
            val drawnAfter = android.os.SystemClock.elapsedRealtime() - opened
            val quiet = ink(rest, 0)
            val expectedOverlap = ink(rest, travel)
            val bodyRest = ink(rest, bodyY, bodyX)
            val bodyBaseline = ink(rest, bodyY - travel, bodyX)
            rest.recycle()
            assertTrue("Expected a distinct answer: rest=$bodyRest shifted=$bodyBaseline",
                bodyRest > bodyBaseline + columns)
            assertTrue("Marker must cross the measured strip: quiet=$quiet marker=$expectedOverlap",
                expectedOverlap > quiet + columns)
            root.performTouchInput {
                down(Offset(center.x, height * .68f))
                moveTo(Offset(center.x, height * .49f), 90L)
                moveTo(Offset(center.x, height * .26f), 90L)
            }
            var overlap = -1
            var shifted = -1
            var original = -1
            try {
                ui.waitUntil(8_000) { ui.onAllNodesWithText("Новый чат").fetchSemanticsNodes().isNotEmpty() }
                assertEquals(chat, vm.activeId.value)
                val deadline = android.os.SystemClock.elapsedRealtime() + 6_000
                do {
                    val held = capture("held")
                    try {
                        shifted = ink(held, bodyY - travel, bodyX)
                        original = ink(held, bodyY, bodyX)
                        overlap = ink(held, 0)
                    } finally { held.recycle() }
                    if (shifted > bodyBaseline + bodyRest / 2 && original < bodyRest / 2) break
                } while (android.os.SystemClock.elapsedRealtime() < deadline)
                assertEquals(chat, vm.activeId.value)
            } finally { root.performTouchInput { up() } }
            ui.waitUntil(10_000) { vm.activeId.value != chat }
            val report = "header before=$quiet, held=$overlap, marker=$expectedOverlap; " +
                "answer before=$bodyRest shiftedBefore=$bodyBaseline held=$original shiftedHeld=$shifted, travel=$travel, drawn after $drawnAfter ms"
            android.util.Log.i("KentoPullQA", report)
            instrument.sendStatus(2, android.os.Bundle().apply { putString("stream", "KentoPullQA: $report") })
            assertTrue("The held frame never displayed the pull: $report",
                shifted > bodyBaseline + bodyRest / 2 && original < bodyRest / 2)
            assertTrue("Message crossed the toolbar: $report", overlap <= quiet + 8)
        } finally { runBlocking { app.db.delete(chat) } }
    }
}
