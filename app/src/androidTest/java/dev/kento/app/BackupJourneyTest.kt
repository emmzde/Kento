package dev.kento.app

import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.data.backup.Backup
import dev.kento.data.backup.BackupPasswordException
import dev.kento.data.db.*
import dev.kento.data.media.LocalMedia
import dev.kento.data.memory.MemoryArchiveEntry
import dev.kento.data.memory.MemoryArchiveSource
import dev.kento.data.memory.MemorySnapshot
import dev.kento.data.net.Usage
import dev.kento.data.settings.ProfileBook
import dev.kento.data.settings.Settings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Independent Room databases and media roots force real primary-key collisions without touching the test app's chats. */
class BackupJourneyTest {
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()

    private fun journey(test: suspend (KentoDb, LocalMedia, KentoDb, LocalMedia) -> Unit) = runBlocking {
        val source = Room.inMemoryDatabaseBuilder(app, KentoDb::class.java).build()
        val target = Room.inMemoryDatabaseBuilder(app, KentoDb::class.java).build()
        val directory = File(app.cacheDir, "backup-test-" + UUID.randomUUID())
        fun local(db: KentoDb, name: String) = LocalMedia(object : ContextWrapper(app) {
            override fun getFilesDir(): File = File(directory, name)
        }, db)
        val previous = app.settings.profiles.first()
        try {
            app.settings.updateBook { ProfileBook(profiles = listOf(Settings(apiKey = "fixture-private-credential"))) }
            test(source, local(source, "source"), target, local(target, "target"))
        } finally {
            source.close()
            target.close()
            directory.deleteRecursively()
            app.settings.updateBook { previous }
        }
    }

    @Test fun restoresLegacyZipAsOnePathWithoutOverwritingADeviceAccount() = journey { _, _, target, media ->
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun add(name: String, value: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value.toByteArray())
                zip.closeEntry()
            }
            add("manifest.json", """{"format":1,"created":1,"chats":1,"messages":2,"files":0}""")
            add("chats.json", """[{"id":"old","title":"From 0.6","updatedAt":11,"pinned":true,"messages":[
                {"id":1,"role":"user","text":"Hello","thoughts":"","state":"done","model":"","issue":"",
                 "imageGeneration":false,"createdAt":10,"sources":"","attachments":[]},
                {"id":2,"role":"assistant","text":"Answer","thoughts":"Reason","state":"active","model":"m","issue":"",
                 "imageGeneration":false,"createdAt":11,"sources":"","attachments":[]}]}]""")
            add("memory.json", """{"version":1,"entries":[],"sources":[]}""")
            add("settings.json", """{"version":2,"profiles":[{"id":"initial","model":"old","apiKey":""}]}""")
        }
        val chats = target.chats()
        chats.start("here", "Local chat", "device")
        val backup = Backup(target, media, app.settings)
        val result = backup.restore { out.toByteArray().inputStream() }
        assertEquals(2, result.messages)
        val rows = chats.recent("old", 10).first()
        assertEquals(listOf("Answer", "Hello"), rows.map { it.text })
        assertEquals(rows[1].id, rows[0].parentId)
        assertTrue(rows[0].id > rows[1].id)
        assertEquals("stopped", rows[0].state)
        assertEquals("Reason", rows[0].thoughts)
        assertEquals("fixture-private-credential", app.settings.profiles.first().active.apiKey)
        assertEquals(0, backup.restore { out.toByteArray().inputStream() }.chats)
    }

    /** Real 0.6.0 export from a clean emulator; never read a document or profile on the host phone.
     * -e legacy060 <base64url> or -e legacy060 file with the synthetic ZIP in the QA files directory.
     * Missing input is a skip, never a successful migration. The hand-built v1 fixture above always runs. */
    @Test fun optionalOriginal060ExportRestoresIntoEmptyRoom() = journey { _, _, target, media ->
        val fixture = InstrumentationRegistry.getArguments().getString("legacy060").orEmpty()
        Assume.assumeTrue("No original 0.6.0 test export supplied", fixture.isNotBlank())
        require(app.packageName.endsWith(".qa"))
        val bytes = if (fixture == "file") {
            val file = File(app.filesDir, "legacy060.zip")
            require(file.length() in 1L..2_097_152L)
            file.readBytes()
        } else java.util.Base64.getUrlDecoder().decode(fixture)
        // The isolated 0.6 emulator has no credentials or conversation traffic. Its positive markers
        // are a manually entered memory fact and a prompt-format setting, imported on a fresh install.
        app.settings.updateBook { ProfileBook() }
        val backup = Backup(target, media, app.settings)
        val restored = backup.restore { bytes.inputStream() }
        val records = mutableMapOf<String, String>()
        ZipInputStream(bytes.inputStream()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.name == "manifest.json" || entry.name == "chats.json")
                    records[entry.name] = input.readBytes().toString(Charsets.UTF_8)
                input.closeEntry()
            }
        }
        val manifest = JSONObject(records.getValue("manifest.json"))
        assertEquals(1, manifest.getInt("format"))
        assertEquals(manifest.getInt("messages"), restored.messages)
        assertEquals(manifest.getInt("files"), restored.files)
        val marker = "KentoUpgrade060Fact42"
        val preference = "KentoUpgrade060Style7"
        assertEquals(1, target.memory().snapshot().entries.count { marker in it.text })
        assertTrue(preference in app.settings.profiles.first().active.promptFormat)
        val old = JSONArray(records.getValue("chats.json"))
        assertEquals(old.length(), restored.chats)
        for (n in 0 until old.length()) {
            val chat = old.getJSONObject(n)
            val id = chat.getString("id")
            val saved = chat.getJSONArray("messages")
            val prior = (0 until saved.length()).map(saved::getJSONObject).sortedBy { it.getLong("id") }
            val rows = target.chats().allMessages(id).sortedBy { it.id }
            assertEquals(prior.map { it.getString("text") }, rows.map { it.text })
            assertEquals(prior.map { it.getString("role") }, rows.map { it.role })
            rows.forEachIndexed { i, row -> assertEquals(rows.getOrNull(i - 1)?.id, row.parentId) }
            assertEquals(rows.lastOrNull()?.id, requireNotNull(target.chats().conversation(id)).leafId)
        }
        assertTrue(app.settings.profiles.first().profiles.all { it.apiKey.isEmpty() })
        assertEquals(0, backup.restore { bytes.inputStream() }.chats)
        assertEquals(1, target.memory().snapshot().entries.count { marker in it.text })
        assertTrue(preference in app.settings.profiles.first().active.promptFormat)
    }

    @Test fun encryptedCopyRejectsDamageThenRestoresTreeDossierLedgerAndMediaOnce() = journey { source, files, target, media ->
        val chats = source.chats()
        val first = chats.start("tree", "Question", "a", connectionId = "initial")
        chats.checkpoint(first, "Original", "Reason", "done")
        val second = requireNotNull(chats.retryBranch("tree", first, "b", "initial"))
        chats.checkpoint(second, "Alternative", "", "done")
        assertTrue(chats.selectBranch("tree", first))
        chats.setResearch(first, "research-trail")
        val cost = Usage(input = 44, output = 8, requests = 1, estimated = 0.002)
        chats.addUsage(first, cost)
        chats.setPrompt(first, 120, 100)
        chats.saveSummary(ChatSummary("tree", first, "Summary"))
        chats.pin("tree", true)
        chats.archive("tree", true)
        chats.organize("tree", "Folder", listOf("tag"))
        val file = UUID.randomUUID().toString()
        File(files.directory, file).writeText("media")
        files.dao.add(listOf(Attachment(file, "tree", first, "photo.jpg", "image/jpeg", 5, "legacy", origin = "generated")))
        chats.ensureChat(Conversation("ephemeral", "Private", 0, temporary = true))
        val temporary = chats.start("ephemeral", "Private", "m")
        source.memory().restore(MemorySnapshot(1,
            listOf(MemoryArchiveEntry("fact1", "fact", "Remember this", false, false),
                MemoryArchiveEntry("fact2", "fact", "Never restore", false, false)),
            listOf(MemoryArchiveSource("fact1", "tree", first), MemoryArchiveSource("fact2", "ephemeral", temporary))))
        val entry = UsageEntry(connectionId = "initial", modelId = "a", chatId = "tree", messageId = first,
            kind = "chat", usage = cost.encode(), priceSource = "estimate")
        source.ledger().addAll(listOf(entry, entry.copy(id = "private", chatId = "ephemeral", messageId = temporary)))
        val out = ByteArrayOutputStream()
        val password = "пароль-копии".toCharArray()
        Backup(source, files, app.settings).save(password) { out }
        val bytes = out.toByteArray()
        val restore = Backup(target, media, app.settings)
        val db = target.chats()
        // Force the branch's first old ID to collide, jumping past free IDs later in the archive.
        repeat(5) { db.start("local$it", "Keep $it", "device") }
        val before = app.settings.profiles.first()
        for ((pwd, data) in listOf("wrong".toCharArray() to bytes, password to bytes.copyOf(bytes.size - 1))) {
            val failure = runCatching { restore.restore(pwd) { data.inputStream() } }.exceptionOrNull()
            assertTrue(failure is BackupPasswordException)
            assertNull(db.conversation("tree"))
            assertTrue(target.ledger().all().isEmpty())
            assertFalse(File(media.directory, file).exists())
            assertEquals(before, app.settings.profiles.first())
        }
        val result = restore.restore(password) { bytes.inputStream() }
        assertEquals(1, result.chats)
        assertEquals(3, result.messages)
        assertEquals(1, result.files)
        assertNull(db.conversation("ephemeral"))
        val rows = db.nodes("tree").first()
        val root = rows.first().id
        assertTrue(root > second)
        assertEquals(listOf(root, root), rows.drop(1).map { it.parentId })
        val restored = requireNotNull(db.conversation("tree"))
        assertTrue(restored.archived && restored.pinned && restored.folderId != null)
        assertEquals("tag", db.tags().first().single().name)
        assertEquals("tree", db.chatTags().first().single().chatId)
        val leaf = requireNotNull(restored.leafId)
        assertEquals(rows[1].id, leaf)
        val message = requireNotNull(db.message("tree", leaf))
        assertEquals("Original", message.text)
        assertEquals("research-trail", message.research)
        assertEquals(cost, Usage.decode(message.usage))
        assertEquals(120, message.promptTokens)
        assertEquals(leaf, db.summary("tree")!!.upToMessageId)
        assertEquals(leaf, target.memory().snapshot().sources.single().messageId)
        assertEquals("Remember this", target.memory().snapshot().entries.single().text)
        assertEquals(leaf, target.ledger().all().single().messageId)
        assertEquals("media", File(media.directory, file).readText())
        assertEquals("generated", media.dao.sent(leaf).single().origin)
        assertTrue(db.selectBranch("tree", rows.last().id))
        assertEquals("Alternative", db.recent("tree", 2).first().first().text)
        assertEquals(0, restore.restore(password) { bytes.inputStream() }.chats)
        assertEquals(1, target.ledger().all().size)
        assertEquals(1, target.memory().snapshot().sources.size)
        assertEquals("fixture-private-credential", app.settings.profiles.first().active.apiKey)
    }
}
