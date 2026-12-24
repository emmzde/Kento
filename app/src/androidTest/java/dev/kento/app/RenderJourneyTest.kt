package dev.kento.app

import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.kento.core.ui.KentoTheme
import dev.kento.feature.chat.ChatViewModel
import dev.kento.feature.chat.Markdown
import dev.kento.feature.chat.StreamingMarkdown
import dev.kento.feature.chat.printableTranscript
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.util.UUID
import java.util.regex.Pattern
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RenderJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val output get() = File(app.getExternalFilesDir(null), "shots").apply { mkdirs() }

    private fun save(name: String, bitmap: Bitmap) {
        try { File(output, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
    }
    private fun shot(name: String) {
        ui.waitForIdle()
        // Accessibility nodes appear before the emulator has composed the bitmap into the display.
        // Don't mistake the preceding spinner or the status bar for an actual diagram.
        repeat(3) {
            ui.mainClock.advanceTimeByFrame()
            val drawn = CountDownLatch(1)
            ui.runOnUiThread { ui.activity.window.decorView.postOnAnimation { drawn.countDown() } }
            check(drawn.await(5, TimeUnit.SECONDS))
        }
        val chart = name in setOf("s11-flow", "s11-sequence", "s11-mermaid-error")
        repeat(6) { index ->
            Thread.sleep(if (index == 0) 700L else 350L)
            val screenshot = checkNotNull(instrument.uiAutomation.takeScreenshot())
            if (!chart) return save(name, screenshot)
            val pixels = if (screenshot.config != Bitmap.Config.HARDWARE) screenshot
                else checkNotNull(screenshot.copy(Bitmap.Config.ARGB_8888, false)).also { screenshot.recycle() }
            var ink = 0
            for (y in pixels.height / 13 until pixels.height * 9 / 10 step 6) {
                for (x in 0 until pixels.width step 6) {
                    val color = pixels.getPixel(x, y)
                    if (Color.red(color) + Color.green(color) + Color.blue(color) > 250) ink++
                }
            }
            if (ink > 48) return save(name, pixels)
            pixels.recycle()
        }
        fail("Diagram screenshot still empty: $name")
    }

    @Test fun copyQuestionAnswerCodeAndSelectedWordOnTheEmulator() {
        Assume.assumeTrue(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", ignoreCase = true))
        val vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value }
        val id = UUID.randomUUID().toString()
        val question = "Как скопировать фрагмент?"
        val first = "KentoSelection"
        val code = "val answer = 42"
        val answer = "$first sample\n\n```kotlin\n$code\n```"
        val clipboard = checkNotNull(ui.activity.getSystemService(ClipboardManager::class.java))
        fun copied(expected: String, click: () -> Unit) {
            val changed = CountDownLatch(1)
            val listener = ClipboardManager.OnPrimaryClipChangedListener { changed.countDown() }
            clipboard.addPrimaryClipChangedListener(listener)
            try {
                click()
                assertTrue("Clipboard did not receive the test copy", changed.await(5, TimeUnit.SECONDS))
                assertTrue("Copied fragment differs", clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected)
            } finally { clipboard.removePrimaryClipChangedListener(listener) }
        }
        try {
            runBlocking {
                val reply = app.db.start(id, question, "test")
                app.db.checkpoint(reply, answer, "", "done")
            }
            ui.runOnIdle { vm.select(id) }
            ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("Скопировать код").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(question).performClick()
            copied(question) { ui.onNodeWithContentDescription("Скопировать сообщение").performClick() }
            copied(code) { ui.onNodeWithContentDescription("Скопировать код").performClick() }
            copied(answer) { ui.onNodeWithContentDescription("Скопировать ответ").performClick() }
            ui.onNodeWithContentDescription("Действия с ответом").performClick()
            ui.onNodeWithText("Выделить текст").performClick()
            val text = ui.onNode(hasText(answer) and hasAnyAncestor(isDialog()), useUnmergedTree = true)
            val layout = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            val position = layout.single().getBoundingBox(4).center
            text.performTouchInput { longClick(position) }
            shot("s11-selection-handles")
            val device = UiDevice.getInstance(instrument)
            val copy = checkNotNull(device.wait(Until.findObject(By.text(Pattern.compile("(?iu)(Copy|Копировать)"))), 6_000)) {
                "No Android copy action after long press"
            }
            copied(first) { copy.click() }
        } finally { runBlocking { app.db.delete(id) } }
    }

    /** Optional end-to-end check on the isolated QA emulator, never a printer or a cloud destination. */
    @Test fun systemPrintChooser() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.getString("verifyPdf") == "true" && Build.FINGERPRINT.contains("generic") ||
            args.getString("verifyPdf") == "true" && Build.MODEL.contains("sdk", ignoreCase = true))
        val device = UiDevice.getInstance(instrument)
        val vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value }
        val id = UUID.randomUUID().toString()
        val answer = "Таблица для печати\n\n| A | B |\n|---|---|\n| one | two |\n\n" +
            "```kotlin\nval answer = 42\n```\n\n\\[\\frac{1}{2}+\\frac{1}{2}=1\\]"
        try {
            runBlocking {
                val reply = app.db.start(id, "Проверка PDF", "test")
                app.db.checkpoint(reply, answer, "", "done")
            }
            ui.runOnIdle { vm.select(id) }
            ui.waitUntil(15_000) { ui.onAllNodesWithText("Проверка PDF").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithContentDescription("Ещё").performClick()
            ui.onNodeWithText("Экспортировать").performClick()
            ui.onNodeWithText("PDF").performClick()
            // Let the Compose frame and the platform main looper finish the hand-off to PrintManager.
            ui.waitForIdle()
            val spooler = "com.android.printspooler"
            ui.waitUntil(45_000) { device.currentPackageName == spooler || vm.problem.value != null }
            check(vm.problem.value == null && device.currentPackageName == spooler) { "No Android print preview" }
            device.waitForIdle()
            Thread.sleep(1_200)
            save("s11-system-print", checkNotNull(instrument.uiAutomation.takeScreenshot()))
            if (args.getString("savePdf") != "true") return
            check(app.packageName == "dev.kento.app.qa" && device.executeShellCommand("getprop ro.kernel.qemu").trim() == "1")
            // On a clean AOSP image no destination is selected. Choose only the built-in PDF entry.
            val savePdf = By.pkg(spooler).text(Pattern.compile("(?iu)(save as PDF|сохранить как PDF|сохранить в формате PDF)"))
            if (!device.hasObject(savePdf)) {
                val empty = By.pkg(spooler).text(Pattern.compile("(?iu)(select a printer|выберите принтер)"))
                checkNotNull(device.wait(Until.findObject(empty), 7_000)) { "Unexpected print destination" }.click()
                checkNotNull(device.wait(Until.findObject(savePdf), 8_000)) { "No local PDF entry" }.click()
                device.waitForIdle()
            }
            // The same resource ID would print to a printer. Require the PDF-only description too.
            val pdfAction = By.res(spooler, "print_button")
                .desc(Pattern.compile("(?iu)(save to PDF|сохранить в формате PDF|сохранить как PDF)[.]?"))
                .enabled(true)
            val button = checkNotNull(device.wait(Until.findObject(pdfAction), 15_000)) { "No Save to PDF action" }
            check(device.currentPackageName == spooler && device.hasObject(savePdf))
            save("s11-pdf-ready", checkNotNull(instrument.uiAutomation.takeScreenshot()))
            button.click()
            device.saveInEmulatorDownloads("Kento-s11-" + id.take(8) + ".pdf", app.packageName)
        } finally {
            repeat(3) {
                if (device.currentPackageName in setOf("com.android.documentsui", "com.google.android.documentsui", "com.android.printspooler"))
                    device.pressBack()
            }
            runBlocking { app.db.delete(id) }
        }
    }

    @Test fun streamingTailNeverSplitsEmojiOrCombiningMarksInTheFade() {
        val prefix = "Текст: "
        val clusters = listOf("👨‍👩‍👧‍👦", "👍🏽", "и\u0306", "🇦🇿")
        val sample = prefix + clusters.joinToString("")
        ui.runOnUiThread {
            ui.activity.setContent { KentoTheme { Column(Modifier.systemBarsPadding()) { StreamingMarkdown(sample) } } }
        }
        val label = ui.onNodeWithText(sample).assertIsDisplayed()
        val layout = mutableListOf<TextLayoutResult>()
        label.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        val output = layout.single().layoutInput.text
        assertEquals(sample, output.text)
        val styles = output.spanStyles
        assertEquals(clusters, styles.map { sample.substring(it.start, it.end) })
    }

    @Test fun twoOfflineDiagramsFullscreenAndParseError() {
        val source = mutableStateOf("```mermaid\nflowchart TD\nA[Input] --> B{Valid?}\nB -->|Yes| C[Output]\nB -->|No| A\n```")
        ui.runOnUiThread {
            ui.activity.setContent {
                KentoTheme { Column(Modifier.systemBarsPadding()) { key(source.value) { Markdown(source.value) } } }
            }
        }
        fun awaitDiagram(name: String) {
            ui.waitUntil(35_000) {
                ui.onAllNodesWithContentDescription("Открыть диаграмму").fetchSemanticsNodes().isNotEmpty() ||
                    ui.onAllNodesWithText("Ошибка диаграммы", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            shot(name)
            ui.onNodeWithContentDescription("Открыть диаграмму").assertIsDisplayed()
        }
        awaitDiagram("s11-flow")
        ui.onNodeWithContentDescription("Открыть диаграмму").performClick()
        ui.onNodeWithText("Сохранить PNG").assertIsDisplayed()
        ui.onNodeWithText("Показать код").performClick()
        ui.onNodeWithContentDescription("Скопировать код").assertIsDisplayed()
        ui.onNodeWithContentDescription("Назад").performClick()
        ui.runOnIdle { source.value = "```mermaid\nsequenceDiagram\nAlice->>Bob: Hello\nBob-->>Alice: Hi!\n```" }
        awaitDiagram("s11-sequence")
        ui.runOnIdle { source.value = "```mermaid\nnot_a_diagram\n```" }
        ui.waitUntil(25_000) { ui.onAllNodesWithText("Ошибка диаграммы", substring = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("not_a_diagram").assertIsDisplayed()
        shot("s11-mermaid-error")
    }

    private fun web(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) web(view.getChildAt(i))?.let { return it }
        return null
    }

    @Test fun sandboxNoFilesScriptsOrNetworkAndConsentIsPerPage() {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 29)
        MockWebServer().use { server ->
            val url = server.url("/example")
            val source = "```html\n<h1>Preview</h1><img src='$url'><img src='file:///test'><img src='content://test'>" +
                "<script>document.title='unexpected'</script>\n```"
            ui.runOnUiThread { ui.activity.setContent { KentoTheme { Column(Modifier.systemBarsPadding()) { Markdown(source) } } } }
            fun openPreview() {
                // Require a visible label, not merely a clickable region with no Compose text.
                val button = hasText("Предпросмотр") and hasClickAction()
                ui.waitUntil(15_000) { ui.onAllNodes(button).fetchSemanticsNodes().size == 1 }
                ui.onNode(button).assertIsDisplayed().performClick()
            }
            fun verify(network: Boolean) {
                ui.waitUntil(12_000) {
                    ui.runOnUiThread {
                        WindowInspector.getGlobalWindowViews().mapNotNull(::web).any { view ->
                            view.progress == 100 && view.settings.blockNetworkLoads != network
                        }
                    }
                }
                ui.runOnUiThread {
                    val page = WindowInspector.getGlobalWindowViews().mapNotNull(::web).first()
                    assertEquals(!network, page.settings.blockNetworkLoads)
                    assertFalse(page.settings.allowFileAccess)
                    assertFalse(page.settings.allowContentAccess)
                    assertFalse(page.settings.javaScriptEnabled)
                    assertFalse(page.settings.domStorageEnabled)
                    assertNotEquals("unexpected", page.title)
                }
                assertEquals(0, server.requestCount)
            }
            openPreview()
            verify(false)
            shot("s11-html")
            // An AndroidView can overpaint the dialog even though all its Compose nodes still exist.
            // Inspect the actual captured frame, including the window offset of the full-screen dialog.
            val origin = IntArray(2)
            ui.runOnUiThread {
                WindowInspector.getGlobalWindowViews().first { web(it) != null }.getLocationOnScreen(origin)
            }
            val frame = checkNotNull(BitmapFactory.decodeFile(File(output, "s11-html.png").path))
            try {
                fun checkContrast(label: String, node: SemanticsMatcher) {
                    val bounds = ui.onNode(node and hasAnyAncestor(isDialog()))
                        .assertIsDisplayed().fetchSemanticsNode().boundsInWindow
                    var dark = 0
                    var light = 0
                    var samples = 0
                    for (y in bounds.top.toInt() until bounds.bottom.toInt() step 2) {
                        for (x in bounds.left.toInt() until bounds.right.toInt() step 2) {
                            val pixel = frame.getPixel(origin[0] + x, origin[1] + y)
                            if (Color.red(pixel) < 60 && Color.green(pixel) < 60 && Color.blue(pixel) < 60) dark++
                            if (Color.red(pixel) > 115 && Color.green(pixel) > 115 && Color.blue(pixel) > 115) light++
                            samples++
                        }
                    }
                    assertTrue("$label covered: dark=$dark light=$light total=$samples", dark > samples / 2 && light > 8)
                }
                checkContrast("Back", hasContentDescription("Назад"))
                checkContrast("Header", hasText("Предпросмотр"))
                checkContrast("Network notice", hasText("Сеть отключена.", substring = true))
            } finally { frame.recycle() }
            ui.onNodeWithText("Загрузить внешние ресурсы").performClick()
            verify(true) // even permission for HTTPS never authorizes the plain HTTP fixture
            ui.onNodeWithContentDescription("Назад").performClick()
            openPreview()
            verify(false)
        }
    }

    @Test fun inChatSearchJumpsBeyondPageAndSelectionCoversTheAnswer() {
        val vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value }
        val id = UUID.randomUUID().toString()
        val needle = "Далёкое совпадение"
        try {
            runBlocking {
                repeat(34) { i ->
                    val reply = app.db.start(id, "Вопрос $i", "test")
                    app.db.checkpoint(reply, if (i == 0) needle else "Ответ $i", "", "done")
                }
            }
            ui.runOnIdle { vm.select(id) }
            ui.waitUntil(15_000) { ui.onAllNodesWithText("Ответ 33").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithContentDescription("Ещё").performClick()
            ui.onNodeWithText("Найти в чате").performClick()
            ui.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextInput("далёкое")
            ui.waitUntil(10_000) { ui.onAllNodesWithText(needle).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(needle).performClick()
            ui.waitUntil(10_000) { ui.onAllNodes(hasText(needle) and hasAnyAncestor(isDialog()).not()).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(needle).assertIsDisplayed()
            ui.onAllNodesWithContentDescription("Действия с ответом").onLast().performClick()
            ui.onNodeWithText("Выделить текст").performClick()
            ui.onNodeWithText("Выделить текст").assertIsDisplayed()
            ui.onNode(hasText(needle) and hasAnyAncestor(isDialog())).assertIsDisplayed()
            shot("s11-select")
        } finally { runBlocking { app.db.delete(id) } }
    }

    /** Same CommonMark, JLatexMath and syntax HTML as the print service, in a deterministic one-page PDF. */
    @Test fun printPreviewRendersTableCodeAndFormulaInAReadablePdf() {
        val markdown = "# Kento\n\n## Диалог\n\n| A | B |\n|---|---|\n| one | two |\n\n" +
            "```kotlin\nval answer = 42\n```\n\n\\[\\frac{1}{2}+\\frac{1}{2}=1\\]"
        val html = printableTranscript(markdown)
        assertTrue(html.contains("<table>") && html.contains("<span style=") && html.contains("data:image/png;base64"))
        val loaded = CountDownLatch(1)
        val web = ui.runOnUiThread {
            WebView(ui.activity).apply {
                settings.blockNetworkLoads = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        view.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) { loaded.countDown() }
                        })
                    }
                }
                ui.activity.setContentView(this)
                loadData(android.util.Base64.encodeToString(html.toByteArray(), android.util.Base64.NO_WRAP), "text/html", "base64")
            }
        }
        assertTrue(loaded.await(25, TimeUnit.SECONDS))
        val file = File(output, "s11-preview.pdf")
        ui.runOnUiThread {
            val pdf = PdfDocument()
            try {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(web.width, web.height, 1).create())
                page.canvas.drawColor(Color.WHITE)
                web.draw(page.canvas)
                pdf.finishPage(page)
                file.outputStream().use(pdf::writeTo)
            } finally {
                pdf.close()
                (web.parent as? ViewGroup)?.removeView(web)
                web.destroy()
            }
        }
        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
            assertEquals(1, renderer.pageCount)
            renderer.openPage(0).use { page ->
                val image = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                var ink = 0
                for (y in 0 until image.height step 4) for (x in 0 until image.width step 4)
                    if (Color.red(image.getPixel(x, y)) < 210) ink++
                save("s11-preview", image)
                assertTrue("PDF has no visible content", ink > 80)
            }
        }
    }
}
