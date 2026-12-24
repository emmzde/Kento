package dev.kento.data.backup

import dev.kento.data.db.*
import dev.kento.data.memory.MemorySnapshot
import dev.kento.data.settings.*
import dev.kento.data.tools.*
import dev.kento.llm.Compatibility
import dev.kento.llm.ConnectionProxy
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun legacy(chats: String, extra: String? = null): File {
        val file = tmp.newFile()
        ZipOutputStream(file.outputStream()).use { out ->
            fun add(name: String, payload: String) {
                out.putNextEntry(ZipEntry(name))
                out.write(payload.toByteArray())
                out.closeEntry()
            }
            add("manifest.json", """{"format":1,"created":7,"chats":1,"messages":2,"files":0}""")
            add("chats.json", chats)
            add("settings.json", """{"version":2,"profiles":[{"model":"old","systemPrompt":"legacy"}]}""")
            if (extra != null) add(extra, "x")
        }
        return file
    }

    private val oldChat = """[{"id":"a","title":"test","updatedAt":1234,"messages":[
        {"id":4,"role":"user","text":"question"},{"id":7,"role":"assistant","text":"answer"}]}]"""

    @Test fun readsOriginalZipAsASingleBranch() {
        val records = BackupZip.read(legacy(oldChat), tmp.newFolder())
        val row = records.chats.single()
        assertEquals(7L, row.leafId)
        assertNull(row.messages.first().parentId)
        assertEquals(4L, row.messages.last().parentId)
        assertEquals("old", records.book!!.active.model)
        assertEquals("legacy", records.book.active.systemPrompt)
    }

    @Test fun rejectsTruncatedZipUnsafeEntryInconsistentCountsAndInvalidAncestry() {
        fun rejected(file: File) = assertTrue(runCatching { BackupZip.read(file, tmp.newFolder()) }.isFailure)
        val truncated = legacy(oldChat)
        truncated.writeBytes(truncated.readBytes().dropLast(2).toByteArray())
        rejected(truncated)
        rejected(legacy(oldChat, "media/../other"))
        rejected(legacy("[]"))
        val row = BackupMessage(9, "assistant", "text", parentId = 40)
        val chat = BackupChat("a", "test", 0, messages = listOf(row), leafId = 9)
        val manifest = BackupManifest(2, 0, 1, 1, 0)
        val records = BackupRecords(listOf(chat), null, null, BackupMetadata())
        assertTrue(runCatching { records.validate(manifest) }.isFailure)
        val bad = BackupFile("../out", "x", "text/plain", 0, "")
        val inline = chat.copy(messages = listOf(row.copy(parentId = null, attachments = listOf(bad))))
        assertTrue(runCatching { records.copy(chats = listOf(inline)).validate(manifest.copy(files = 1)) }.isFailure)
        val bytes = ByteArrayOutputStream()
        assertTrue(runCatching { ByteArray(40_000).inputStream().copyBounded(bytes, 12_000) }
            .exceptionOrNull() is BackupSizeException)
        assertTrue(bytes.size() <= 12_000)
    }

    @Test fun roundTripPreservesBranchesDraftsLabelsResearchAndLedger() {
        val directory = tmp.newFolder()
        val id = UUID.randomUUID().toString()
        File(directory, id).writeText("note")
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest("note".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val file = BackupFile(id, "note.txt", "text/plain", 4, hash)
        val rows = listOf(BackupMessage(5, "user", "question"),
            BackupMessage(8, "assistant", "A", usage = "cost", research = "trail", parentId = 5),
            BackupMessage(13, "assistant", "B", parentId = 5, toolLog = "result"))
        val chat = BackupChat("c", "title", 7, true, rows, 8, folderId = "f", drafts = listOf(file),
            summary = BackupSummary(5, "context", 100))
        val ledger = UsageEntry(connectionId = "initial", modelId = "m", chatId = "c", messageId = 8,
            kind = "chat", usage = "cost", priceSource = "estimate")
        val metadata = BackupMetadata(listOf(Folder("f", "one")), listOf(Tag("t", "tag")), listOf(ChatTag("c", "t")), listOf(ledger))
        val records = BackupRecords(listOf(chat), MemorySnapshot(1, emptyList(), emptyList()), ProfileBook(), metadata)
        val archive = tmp.newFile()
        BackupZip.write(records, directory, archive.outputStream())
        assertEquals(records, BackupZip.read(archive, tmp.newFolder()))
    }

    @Test fun authenticatedFramesRejectWrongPasswordTamperingAndMissingOrExtraRecords() {
        val password = "архив 🔑 user".toCharArray()
        val payload = ByteArray(180_000) { (it % 77).toByte() }
        fun sealCopy() = ByteArrayOutputStream().also { out ->
            BackupEnvelope.output(out, password).use { it.write(payload) }
        }.toByteArray()
        fun open(bytes: ByteArray, pwd: CharArray? = password) = ByteArrayOutputStream().also { out ->
            BackupEnvelope.decode(bytes.inputStream(), out, pwd)
        }.toByteArray()
        val encrypted = sealCopy()
        assertArrayEquals(payload, open(encrypted))
        assertFalse(encrypted.contentEquals(sealCopy()))
        assertTrue(runCatching { open(encrypted, null) }.exceptionOrNull() is BackupPasswordException)
        assertTrue(runCatching { open(encrypted, "wrong".toCharArray()) }.exceptionOrNull() is BackupPasswordException)
        val bad = encrypted.copyOf().also { it[78_500] = (it[78_500].toInt() xor 1).toByte() }
        for (broken in listOf(bad, encrypted.copyOf(encrypted.size - 20), encrypted + byteArrayOf(0))) {
            assertTrue(runCatching { open(broken) }.exceptionOrNull() is BackupPasswordException)
        }
    }

    @Test fun exportedProfilesAndPastedSecretsNeverContainCredentials() {
        val proxy = ConnectionProxy(host = "proxy.test", username = "proxy-user", password = "proxy-pass")
        val account = Settings(apiKey = "test-account-secret", proxy = proxy,
            compatibility = Compatibility(headers = mapOf("Session" to "header-secret")),
            systemPrompt = "do not include test-account-secret or header-secret")
        val tool = McpServer(url = "https://tools.test/mcp", label = "tools",
            headers = mapOf("Authorization" to "Bearer server-secret"), enabled = true,
            oauth = McpToken("https://tools.test/mcp", "oauth-secret", 1000))
        val book = ProfileBook(profiles = listOf(account), web = WebSettings(braveKey = "web-secret"),
            images = ImageEndpoint(apiKey = "image-secret", proxy = proxy),
            speech = SpeechEndpoint(apiKey = "speech-secret", proxy = proxy),
            tools = ToolSettings(servers = listOf(tool), permissions = mapOf("a" to ToolPermission.Allow)),
            prompts = listOf(PromptTemplate("p", "template", "server-secret or web-secret")))
        val exported = Backup.withoutSecrets(book)
        val json = Json.encodeToString(exported)
        book.secrets().forEach { assertFalse(json.contains(it)) }
        assertFalse(json.contains("server-secret"))
        assertTrue(exported.secrets().isEmpty())
        assertFalse(exported.tools.servers.single().enabled)
        assertNull(exported.tools.servers.single().oauth)
        assertTrue(exported.tools.permissions.isEmpty())
        assertEquals("•••", BackupRedactor(book).text("speech-secret"))
        val common = Settings(provider = "ollama", baseUrl = "http://localhost:11434",
            proxy = ConnectionProxy(host = "proxy.local", username = "user", password = "local"),
            compatibility = Compatibility(systemRole = "user"))
        val accountOnly = Backup.withoutSecrets(ProfileBook(profiles = listOf(common))).active
        assertEquals("user", accountOnly.compatibility.systemRole)
        assertEquals("proxy.local", accountOnly.proxy?.host)
        assertEquals(common.baseUrl, accountOnly.baseUrl)
        assertEquals("", accountOnly.proxy?.username)
        assertEquals("", accountOnly.proxy?.password)
    }

    @Test fun mergingNeverMovesKeysOrImportsAutomaticNetworkActions() {
        val active = Settings(apiKey = "local", model = "m")
        val alternate = Settings(id = "other", apiKey = "other-key")
        val current = ProfileBook(profiles = listOf(active, alternate),
            web = WebSettings(braveKey = "web", instance = "https://safe.test"))
        val foreign = Settings(provider = "ollama", baseUrl = "http://127.0.0.1:11434", model = "q")
        val incoming = ProfileBook(profiles = listOf(foreign), privacy = PrivacySettings(lock = true),
            voice = VoiceOptions(assistantVoice = true), roles = mapOf("chat" to ModelRef("initial", "q")),
            web = WebSettings(instance = "https://different.test", modelDecides = true),
            speech = SpeechEndpoint("https://bad.test", "wrong", "stt"), weeklyUpdates = true,
            assistants = listOf(AssistantProfile("helper", "Helper", connectionId = "initial")))
        val restored = Backup.merge(current, incoming)
        assertEquals(active, restored.active)
        assertEquals(alternate, restored.profiles[1])
        assertEquals(current.web, restored.web)
        assertFalse(restored.privacy.lock)
        assertFalse(restored.weeklyUpdates)
        assertFalse(restored.speech.configured)
        val imported = restored.profiles.last()
        assertTrue(imported.needsReview)
        assertFalse(imported.configured)
        assertEquals("", imported.apiKey)
        assertEquals(imported.id, restored.assistants.single().connectionId)
        assertEquals(restored, Backup.merge(restored, incoming))
        val fresh = Backup.merge(ProfileBook(), incoming)
        assertTrue(fresh.active.needsReview)
        assertFalse(fresh.active.configured)
        assertNull(fresh.forRole("chat"))
        assertFalse(fresh.web.modelDecides)
    }

    @Test fun importedProxyAndRemappedFallbackStayInactiveUntilReviewed() {
        val proxy = ConnectionProxy(host = "proxy.test", username = "login", password = "password")
        val primary = Settings(id = "new", apiKey = "primary-secret", model = "first", proxy = proxy,
            reserve = mapOf("first" to listOf(ModelRef("initial", "second"), ModelRef("missing", "wrong"))))
        val other = Settings(id = "initial", provider = "ollama", baseUrl = "http://127.0.0.1:11434", model = "second")
        val source = ProfileBook(profiles = listOf(primary, other), activeId = "new", weeklyUpdates = true,
            roles = mapOf("tts" to ModelRef("new", "speaker"), "speech" to ModelRef("new", "stt")))
        val current = ProfileBook(profiles = listOf(Settings(apiKey = "existing-secret", model = "local")))
        val merged = Backup.merge(current, source)
        val target = merged.profiles.first { it.id == "new" }
        val fallback = merged.profiles.first { it.provider == "ollama" }
        assertNotEquals("initial", fallback.id)
        assertEquals(listOf(ModelRef(fallback.id, "second")), target.reserve.getValue("first"))
        assertEquals(ConnectionProxy(host = "proxy.test"), target.proxy)
        assertTrue(target.needsReview && fallback.needsReview)
        assertFalse(target.configured || fallback.configured)
        assertFalse(merged.weeklyUpdates)
        assertEquals(merged, Backup.merge(merged, source))
        val clean = Backup.merge(ProfileBook(), source)
        assertFalse(clean.speech.configured)
        assertNull(clean.forRole("tts"))
        assertTrue(runCatching {
            Backup.merge(current, source.copy(profiles = listOf(primary.copy(proxy = proxy.copy(port = -1)))))
        }.isFailure)
    }
}
