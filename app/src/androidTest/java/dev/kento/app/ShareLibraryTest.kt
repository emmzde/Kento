package dev.kento.app

import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.kento.data.db.Conversation
import dev.kento.data.media.MediaRequest
import dev.kento.data.media.archive
import dev.kento.data.media.json
import dev.kento.data.media.writeChats
import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.Settings
import dev.kento.data.tools.ToolRefusal
import dev.kento.feature.chat.ChatViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** Only ephemeral test-owned content URIs. All checks are offline and no compose/send tap is issued. */
class ShareLibraryTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private lateinit var vm: ChatViewModel
    private val chats = mutableSetOf<String>()
    private val images = mutableListOf<Uri>()
    private val fixtures = mutableListOf<File>()

    @Before fun setup() {
        vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ChatViewModel::class.java] }
        ui.waitUntil(15_000) { vm.ready.value }
        ui.runOnIdle { vm.newChat(); chats += vm.activeId.value }
    }

    @After fun cleanup() {
        images.forEach { app.contentResolver.delete(it, null, null) }
        fixtures.forEach { it.delete() }
        runBlocking { chats.forEach { app.db.delete(it) }; app.media.recover() }
    }

    private fun image(index: Int): Uri {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 29)
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "kento-$index-" + UUID.randomUUID() + ".png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        images += uri
        val bmp = Bitmap.createBitmap(22, 34, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(0xff123400.toInt() + index)
        try { checkNotNull(resolver.openOutputStream(uri)).use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bmp.recycle() }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }

    private fun share(text: String, vararg uris: Uri): String {
        val old = vm.activeId.value
        val intent = Intent(ui.activity, MainActivity::class.java).apply {
            action = if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND
            type = if (uris.isEmpty()) "text/plain" else "image/png"
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_TEXT, text)
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.single())
            if (uris.size > 1) putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList()))
            // In practice Android may deliver the same URIs twice. They must not duplicate a draft.
            if (uris.isNotEmpty()) clipData = ClipData.newRawUri("image", uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
        }
        ui.runOnIdle { vm.input.value = ""; ui.activity.startActivity(intent) }
        ui.waitUntil(15_000) { vm.activeId.value != old && vm.input.value == text && !vm.importing.value }
        val chat = vm.activeId.value
        chats += chat
        assertFalse(vm.sending.value)
        assertTrue(runBlocking { app.db.allMessages(chat) }.isEmpty())
        val rows = runBlocking { vm.media.dao.observe(chat).first() }
        assertEquals(uris.size, rows.size)
        assertTrue(rows.all { it.messageId == null })
        return chat
    }

    @Test fun systemShareOpensNewDraftForTextOneAndMultipleImages() {
        // Exercise Android's installed manifest before launching the explicit intents below.
        for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            for (mime in listOf("text/plain", "image/png", "application/pdf", "text/csv", "text/markdown",
                "application/json", "application/octet-stream",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document")) {
                val request = Intent(action).setType(mime).setPackage(app.packageName)
                assertEquals("$action $mime", MainActivity::class.java.name,
                    request.resolveActivity(app.packageManager)?.className)
            }
        }
        val first = share("Только текст")
        val a = image(1)
        val second = share("Одна картинка", a)
        val third = share("Две картинки", a, image(2))
        assertEquals(3, setOf(first, second, third).size)
        val rows = runBlocking { vm.media.dao.observe(third).first() }
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription(rows.first().name).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, runBlocking { vm.media.dao.countDraft(second) })
    }

    private fun fixture(extension: String): File =
        File.createTempFile("kento-test-", ".$extension", vm.media.cameraTarget().parentFile).also { fixtures += it }

    private fun import(vararg files: File) = runBlocking {
        vm.media.import(vm.activeId.value, files.map { FileProvider.getUriForFile(app, app.packageName + ".capture", it) })
    }

    @Test fun libraryTypeChatAndDeleteLeaveChatAndOtherFilesIntact() {
        val notes = fixture("md").apply { writeText("# Черновик") }
        val photo = fixture("png")
        val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try { photo.outputStream().use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bmp.recycle() }
        import(photo, notes)
        val id = vm.activeId.value
        val files = runBlocking {
            val reply = app.db.start(id, "Библиотека QA", "test")
            app.db.checkpoint(reply, "Готово", "", "done")
            vm.media.dao.observe(id).first()
        }
        val doc = files.single { it.name == notes.name }
        ui.onNodeWithContentDescription("История чатов").performClick()
        ui.onNodeWithText("Файлы").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText(notes.name).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Все файлы").performClick()
        ui.onNodeWithText("Документы").performClick()
        ui.onNodeWithText(photo.name).assertDoesNotExist()
        ui.onNodeWithText("Все чаты").performClick()
        ui.onNode(hasText("Библиотека QA") and hasAnyAncestor(isPopup())).performClick()
        ui.onNodeWithText(notes.name).performClick()
        ui.onNodeWithText("Открыть").assertExists()
        ui.onNodeWithText("Поделиться").assertExists()
        ui.onNodeWithText("Сохранить как…").assertExists()
        ui.onNodeWithText("Удалить").performClick()
        ui.onNodeWithText("Удалить файл?").assertExists()
        ui.onNodeWithText("Удалить").performClick()
        ui.waitUntil(10_000) { !vm.media.file(doc).exists() && !vm.importing.value }
        assertTrue(vm.media.file(files.single { it.id != doc.id }).isFile)
        assertEquals(2, runBlocking { app.db.allMessages(id) }.size)
    }

    @Test fun librarySavesTheOriginalToLocalDownloadsOnTheEmulator() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("verifyDownloads") == "true")
        val instrument = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrument)
        check(device.executeShellCommand("getprop ro.kernel.qemu").trim() == "1" && app.packageName == "dev.kento.app.qa")
        val notes = File(vm.media.cameraTarget().parentFile, "Конспект занятия.txt").also {
            check(it.createNewFile())
            fixtures += it
            it.writeText("Первый закон Ньютона\nВ инерциальной системе тело сохраняет скорость, если сумма сил равна нулю.\n")
        }
        import(notes)
        val topic = "Как повторить механику?"
        runBlocking {
            val reply = app.db.start(vm.activeId.value, topic, "test")
            app.db.checkpoint(reply, "Начни с законов Ньютона.", "", "done")
        }
        val target = "Kento-s19-" + UUID.randomUUID().toString().take(8) + ".txt"
        val expected = MessageDigest.getInstance("SHA-256").digest(notes.readBytes()).joinToString("") { "%02x".format(it) }
        try {
            ui.onNodeWithContentDescription("История чатов").performClick()
            ui.onNodeWithText("Файлы").performClick()
            ui.waitUntil(15_000) { ui.onAllNodesWithText(notes.name).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("Все чаты").performClick()
            ui.onNode(hasText(topic) and hasAnyAncestor(isPopup())).performClick()
            ui.onNodeWithText(notes.name).assertIsDisplayed()
            ui.waitForIdle()
            device.waitForIdle()
            check(device.currentPackageName == app.packageName)
            val shot = checkNotNull(instrument.uiAutomation.takeScreenshot())
            try {
                val out = File(app.getExternalFilesDir(null), "shots").apply { mkdirs() }
                File(out, "s19-library.png").outputStream().use { check(shot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { shot.recycle() }
            ui.onNodeWithText(notes.name).performClick()
            ui.onNodeWithText("Сохранить как…").performClick()
            device.saveInEmulatorDownloads(target, app.packageName)
            ui.waitUntil(12_000) {
                device.executeShellCommand("sha256sum /sdcard/Download/$target").substringBefore(' ') == expected
            }
            android.util.Log.i("KentoMediaQA", "Saved $target $expected")
        } finally {
            if (device.currentPackageName in setOf("com.android.documentsui", "com.google.android.documentsui"))
                device.pressBack()
        }
    }

    @Test fun fileRangesAndNativePdfPixelsVersusTextFallback() {
        val notes = fixture("kt").apply { writeText("first\nsecond\nthird") }
        val pdf = fixture("pdf")
        PdfDocument().apply {
            for (i in 1..3) {
                val page = startPage(PdfDocument.PageInfo.Builder(320, 400, i).create())
                page.canvas.drawText("Chapter $i", 14f, 60f, Paint().apply { textSize = 19f })
                finishPage(page)
            }
            pdf.outputStream().use(::writeTo)
            close()
        }
        val photo = fixture("png")
        val bitmap = Bitmap.createBitmap(34, 34, Bitmap.Config.ARGB_8888)
        try { photo.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        import(notes, pdf, photo)
        val chat = vm.activeId.value
        runBlocking {
            val reply = app.db.start(chat, "Прочитай", "test")
            app.db.checkpoint(reply, "Итог", "", "done")
            val rows = vm.media.dao.sentInChat(chat)
            val request = MediaRequest(vm.media)
            val supported = Settings(model = "test", catalog = listOf(ModelOption("test", pdf = true, vision = true)))
            val native = request.prepare(supported, rows) {}
            assertEquals(3, native.pdfPages)
            assertEquals("data:application/pdf;base64," + Base64.getEncoder().encodeToString(pdf.readBytes()), native.files.single())
            assertEquals("data:image/png;base64," + Base64.getEncoder().encodeToString(photo.readBytes()), native.images.single())
            val fallback = request.prepare(Settings(), rows.filter { it.mime == "application/pdf" }) {}
            assertTrue(fallback.files.isEmpty() && "Chapter 1" in fallback.text && "Chapter 3" in fallback.text)
            val reader = request.tools(rows, true).single { it.name == "read_file" }
            suspend fun read(id: String, page: Boolean) = reader.run(buildJsonObject {
                put("uri", id)
                put(if (page) "first_page" else "first_line", 2)
                put(if (page) "last_page" else "last_line", 2)
            }).text
            val text = read(rows.first().id, false)
            assertTrue("second" in text && "first" !in text && "third" !in text)
            val pages = read(rows[1].id, true)
            assertTrue("Chapter 2" in pages && "Chapter 3" !in pages)
            assertTrue(runCatching { read("../other", false) }.exceptionOrNull() is ToolRefusal)
            val archive = vm.media.archive(chat, true).json(emptyList()).jsonObject
            assertEquals(3, archive.getValue("attachments").jsonArray.size)
            assertEquals(reply, archive.getValue("leafId").jsonPrimitive.long)
        }
    }

    @Test fun temporaryChatsAndSelfReferencesDoNotEnterTheLibrary() {
        val chat = vm.activeId.value
        runBlocking { app.db.ensureChat(Conversation(chat, "Private", 1, temporary = true)) }
        val notes = fixture("md").apply { writeText("private") }
        val uri = FileProvider.getUriForFile(app, app.packageName + ".capture", notes)
        assertFalse(vm.media.validShareUri(uri))
        assertFalse(vm.media.validShareUri(Uri.fromFile(notes)))
        import(notes)
        runBlocking {
            val row = vm.media.dao.observe(chat).first().single()
            assertFalse(vm.media.dao.cacheAllowed(row.id))
            assertTrue(vm.media.dao.library().first().none { it.id == row.id })
            assertNotEquals(chat, vm.media.dao.latestDraft())
            assertTrue(runCatching { vm.media.archive(chat, true) }.isFailure)
        }
    }

    @Test fun multiChatJsonRoundTripsAllBranchesWhileMarkdownFollowsTheSelectedLeaf() {
        val a = vm.activeId.value
        val b = UUID.randomUUID().toString()
        chats += b
        runBlocking {
            val first = app.db.start(a, "First question", "test")
            app.db.checkpoint(first, "unselected", "", "done")
            val second = checkNotNull(app.db.retryBranch(a, first, "test"))
            app.db.checkpoint(second, "selected answer", "thought", "done")
            app.db.organize(a, "Study", listOf("QA"))
            app.db.checkpoint(app.db.start(b, "Another question", "test"), "Another answer", "", "done")
            val output = java.io.StringWriter()
            vm.media.writeChats(output, listOf(a, b, a), true, false, false, emptyList())
            val saved = Json.parseToJsonElement(output.toString()).jsonObject
            val rows = saved.getValue("chats").jsonArray
            assertEquals(2, rows.size)
            val chat = rows.first().jsonObject
            assertEquals(second, chat.getValue("leafId").jsonPrimitive.long)
            assertEquals(3, chat.getValue("messages").jsonArray.size)
            assertEquals("Study", chat.getValue("folderName").jsonPrimitive.content)
            assertEquals("QA", chat.getValue("tags").jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content)
            val md = java.io.StringWriter()
            vm.media.writeChats(md, listOf(a, b), false, false, false, emptyList())
            val text = md.toString()
            assertTrue("selected answer" in text && "Another answer" in text)
            assertFalse("unselected" in text || "thought" in text)
        }
    }
}
