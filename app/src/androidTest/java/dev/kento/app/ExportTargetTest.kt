package dev.kento.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.feature.chat.ChatViewModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Click actual UI and inspect the resulting grants and bytes. Only the external app selection is stubbed.
 * No share leaves the test process. The content resolver reads/writes real files via Android FileProvider. */
class ExportTargetTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var vm: ChatViewModel
    private lateinit var chat: String
    private val files = mutableListOf<File>()
    private val picks = LinkedBlockingQueue<Intent>()
    @Volatile private var target: Uri? = null
    private val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            return when (intent.action) {
                Intent.ACTION_CREATE_DOCUMENT -> {
                    picks.add(Intent(intent))
                    Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(checkNotNull(target)))
                }
                Intent.ACTION_CHOOSER -> {
                    picks.add(Intent(intent))
                    Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
                else -> null
            }
        }
    }

    private fun fixture(ext: String) = File.createTempFile("kento-test-", ".$ext", vm.media.cameraTarget().parentFile)
        .also { files += it }

    private fun uri(file: File) = FileProvider.getUriForFile(app, app.packageName + ".capture", file)

    @Before fun prepare() {
        vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value }
        chat = ui.runOnIdle { vm.newChat(); vm.activeId.value }
        instrument.addMonitor(monitor)
    }

    @After fun cleanup() {
        instrument.removeMonitor(monitor)
        files.forEach { it.delete() }
        if (::chat.isInitialized) runBlocking { app.db.delete(chat); app.media.recover() }
    }

    private fun sendFixture() {
        runBlocking {
            val reply = app.db.start(chat, "Проверка экспорта", "test")
            app.db.checkpoint(reply, "Test answer 123", "Hidden thought", "done")
        }
        ui.waitUntil(15_000) { ui.onAllNodesWithText("Test answer 123").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tapped(label: String): Intent {
        ui.onNodeWithText(label).performClick()
        return checkNotNull(picks.poll(6, TimeUnit.SECONDS)) { "No intent for $label" }
    }

    @Test fun markdownAndJsonAreWrittenThroughTheSystemDocumentContract() {
        sendFixture()
        fun export(label: String, mime: String, ext: String): String {
            val saved = fixture(ext)
            target = uri(saved)
            ui.onNodeWithContentDescription("Ещё").performClick()
            ui.onNodeWithText("Экспортировать").performClick()
            val intent = tapped(label)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
            assertTrue(intent.hasCategory(Intent.CATEGORY_OPENABLE))
            assertEquals(mime, intent.type)
            assertEquals("Kento.$ext", intent.getStringExtra(Intent.EXTRA_TITLE))
            ui.waitUntil(10_000) { saved.length() > 0 && "Test answer 123" in saved.readText() }
            return saved.readText()
        }
        val markdown = export("Markdown", "text/markdown", "md")
        assertTrue("Проверка экспорта" in markdown && "Hidden thought" !in markdown)
        val json = export("JSON", "application/json", "json")
        val root = Json.parseToJsonElement(json).jsonObject
        val row = root.getValue("chats").jsonArray.single().jsonObject
        assertEquals(2, row.getValue("messages").jsonArray.size)
        assertTrue("Hidden thought" in json)
    }

    @Suppress("DEPRECATION")
    @Test fun libraryOpenShareOnlyGrantReadAndSavingKeepsTheOriginalBytes() {
        val original = fixture("txt").apply { writeText("Сохранение файла\nTwo lines\n") }
        runBlocking { vm.media.import(chat, listOf(uri(original))) }
        sendFixture()
        ui.onNodeWithContentDescription("История чатов").performClick()
        ui.onNodeWithText("Файлы").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText(original.name).fetchSemanticsNodes().isNotEmpty() }
        fun openMenu() = ui.onNodeWithText(original.name).performClick()
        for ((label, action) in listOf("Открыть" to Intent.ACTION_VIEW, "Поделиться" to Intent.ACTION_SEND)) {
            openMenu()
            val chooser = tapped(label)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val intent = checkNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(action, intent.action)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val source = checkNotNull(intent.clipData?.getItemAt(0)?.uri)
            assertEquals("content", source.scheme)
            assertEquals(app.packageName + ".capture", source.authority)
            assertEquals(source, if (action == Intent.ACTION_SEND) intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) else intent.data)
            val bytes = checkNotNull(app.contentResolver.openInputStream(source)).use { it.readBytes() }
            assertArrayEquals(original.readBytes(), bytes)
        }
        val saved = fixture("txt")
        target = uri(saved)
        openMenu()
        val intent = tapped("Сохранить как…")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals(original.name, intent.getStringExtra(Intent.EXTRA_TITLE))
        ui.waitUntil(10_000) { saved.length() == original.length() }
        assertArrayEquals(original.readBytes(), saved.readBytes())
    }
}
