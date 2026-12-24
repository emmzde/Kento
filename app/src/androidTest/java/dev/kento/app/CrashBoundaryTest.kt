package dev.kento.app

import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.core.ui.KentoTheme
import dev.kento.data.settings.*
import dev.kento.feature.chat.ChatViewModel
import dev.kento.feature.chat.Markdown
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runners.model.Statement

/** Moments where Android itself kills the app: no exception reaches the code, so only the process can tell. */
class CrashBoundaryTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    // Replies run in the app-wide engine with its foreground service, as they do outside the tests.
    @get:Rule val fixture: TestRule = RuleChain.outerRule(TestRule { base, _ -> object : Statement() {
        override fun evaluate() {
            val before = app.keepRepliesAfterScreen
            app.keepRepliesAfterScreen = true
            try { base.evaluate() } finally { app.keepRepliesAfterScreen = before }
        }
    } }).around(ui)
    private val server = MockWebServer()
    private var restore: ProfileBook? = null
    private var previousBase: String? = null
    private lateinit var vm: ChatViewModel

    @Before fun start() {
        server.useHttps(app.serverTls.sslSocketFactory(), false)
        server.start()
        vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value && vm.settings.value != null }
        restore = runBlocking { app.settings.profiles.first() }
        previousBase = app.apiBase
        app.apiBase = server.url("/v1").toString()
        val account = Settings(model = "fixture-crash", apiKey = "offline-fixture", catalog = listOf(ModelOption("fixture-crash")),
            catalogLoaded = true, catalogVersion = CATALOG_VERSION, catalogAt = System.currentTimeMillis())
        runBlocking { app.settings.updateBook { ProfileBook(listOf(account), account.id, memory = MemorySettings(enabled = false)) } }
        ui.waitUntil(10_000) { vm.settings.value?.model == account.model }
        ui.runOnIdle { vm.newChat() }
    }

    @After fun finish() {
        val chat = vm.activeId.value
        runBlocking {
            app.chatEngine.stop()
            app.db.delete(chat)
            restore?.let { book -> app.settings.updateBook { book } }
        }
        app.apiBase = previousBase
        server.shutdown()
    }

    /**
     * The service of a reply is asked for and given up before Android has started it. A stopped reply gets there within
     * milliseconds, too close to time from the screen, so the engine's own two steps run in one frame here.
     */
    @Test fun aReplyOverBeforeItsServiceStartedKeepsTheAppAlive() {
        val engine = app.chatEngine
        val steps = engine.javaClass.declaredMethods.onEach { it.isAccessible = true }
        val begin = steps.single { it.name.startsWith("begin") }
        val end = steps.single { it.name.startsWith("end") }
        ui.runOnUiThread { begin.invoke(engine); end.invoke(engine, "none") }
        Thread.sleep(500)
        ui.runOnUiThread { begin.invoke(engine) }
        Thread.sleep(500)
        ui.runOnUiThread { end.invoke(engine, "none"); begin.invoke(engine); end.invoke(engine, "none") }
        repeat(3) {
            ui.runOnIdle { vm.input.value = "Stopped at once"; vm.send(); vm.stop() }
            ui.waitUntil(10_000) { !vm.sending.value }
        }
        // Android reports a broken foreground promise a little later, on the main thread.
        Thread.sleep(3_000)
        server.enqueue(RefuselessSse.answer("Still here"))
        ui.runOnIdle { vm.input.value = "Now answer"; vm.send() }
        ui.waitUntil(15_000) { ui.onAllNodesWithText("Still here").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    /** Some phones ship without the system file picker, or have it switched off. */
    @Test fun aMissingFilePickerIsReportedOnTheBackupPage() {
        val picker = shell("pm list packages documentsui").lineSequence().map { it.removePrefix("package:").trim() }.first(String::isNotEmpty)
        fun open(text: String) {
            ui.waitUntil(10_000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(text).performScrollTo().performClick()
        }
        ui.onNodeWithContentDescription("История чатов").performClick()
        ui.onNodeWithContentDescription("Настройки").performClick()
        open("Резервная копия")
        shell("pm disable-user --user 0 $picker")
        try {
            for (action in listOf("Сохранить копию", "Восстановить из копии")) {
                open(action)
                ui.waitUntil(10_000) { ui.onAllNodesWithText("Не удалось открыть выбор файла").fetchSemanticsNodes().isNotEmpty() }
            }
        } finally { shell("pm enable --user 0 $picker") }
    }

    private fun web(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) web(view.getChildAt(i))?.let { return it }
        return null
    }

    /** One page can take down the renderer every WebView of the app shares. */
    @Test fun aDeadPageRendererClosesThePreviewNotTheApp() {
        Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        ui.runOnUiThread { ui.activity.setContent { KentoTheme { Markdown("```html\n<h1>Preview</h1>\n```") } } }
        val button = hasText("Предпросмотр") and hasClickAction()
        ui.waitUntil(15_000) { ui.onAllNodes(button).fetchSemanticsNodes().size == 1 }
        ui.onNode(button).performClick()
        fun page() = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull(::web)
        ui.waitUntil(15_000) { ui.runOnUiThread { page()?.progress == 100 } }
        ui.runOnUiThread { checkNotNull(page()).loadUrl("chrome://crash") }
        ui.waitUntil(40_000) { ui.onAllNodesWithText("Не удалось открыть HTML").fetchSemanticsNodes().isNotEmpty() }
        assertNull(ui.runOnUiThread { page() })
        ui.onNodeWithContentDescription("Назад").performClick()
        ui.onNode(button).assertIsDisplayed()
    }
}
