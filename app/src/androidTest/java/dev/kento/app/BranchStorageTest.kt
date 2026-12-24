package dev.kento.app

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.data.db.*
import dev.kento.data.media.LocalMedia
import dev.kento.data.memory.MemoryPolicy
import dev.kento.data.memory.MemoryTools
import dev.kento.data.net.Usage
import dev.kento.data.settings.AssistantProfile
import dev.kento.data.settings.ProfileBook
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class BranchStorageTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()

    private fun createSchema(db: android.database.sqlite.SQLiteDatabase, version: Int) {
        val schema = InstrumentationRegistry.getInstrumentation().context.assets
            .open("dev.kento.data.db.KentoDb/$version.json").bufferedReader().use { Json.parseToJsonElement(it.readText()) }
            .jsonObject.getValue("database").jsonObject
        for (entity in schema.getValue("entities").jsonArray.map { it.jsonObject }) {
            val table = entity.getValue("tableName").jsonPrimitive.content
            fun sql(o: JsonObject) = o.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table)
            db.execSQL(sql(entity))
            (entity["indices"] as? JsonArray)?.forEach { db.execSQL(sql(it.jsonObject)) }
            (entity["contentSyncTriggers"] as? JsonArray)?.forEach { db.execSQL(it.jsonPrimitive.content) }
        }
        schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
        db.version = version
    }

    @Test fun everyOlderRoomVersionRetainsHistoryAndItsSearchIndex() = runBlocking {
        for (version in 1..11) {
            val name = "branch-v$version-" + UUID.randomUUID()
            try {
                app.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                    createSchema(db, version)
                    db.execSQL("INSERT INTO chats (id, title, updatedAt) VALUES ('c','Conversation',42)")
                    db.execSQL("""INSERT INTO messages (id, chatId, role, text, thoughts, state, model, issue) VALUES
                        (1,'c','user','recovertoken','','done','',''),
                        (2,'c','assistant','retained','','done','model','')""")
                }
                val room = Room.databaseBuilder(app, KentoDb::class.java, name).build()
                try {
                    val chats = room.chats()
                    assertEquals("v$version", listOf(2L, 1L), chats.recent("c", 10).first().map { it.id })
                    assertEquals("v$version", 1L, chats.promptFor("c", 2).id)
                    assertEquals("v$version", "recovertoken", chats.searchText("recovertoken*").single().text)
                    val next = chats.start("c", "newtoken", "model")
                    chats.checkpoint(next, "next", "", "done")
                    assertEquals("v$version", 2L, chats.promptFor("c", next).parentId)
                    assertEquals("v$version", "newtoken", chats.searchText("newtoken*").single().text)
                    chats.delete("c")
                    assertTrue("v$version", chats.searchText("recovertoken* OR newtoken*").isEmpty())
                } finally { room.close() }
            } finally { app.deleteDatabase(name) }
        }
    }

    @Test fun version12InterleavedMessagesBecomeIndependentTreesWithOneLegacyCharge() = runBlocking {
        val name = "branch-migration-" + UUID.randomUUID()
        try {
            app.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                createSchema(db, 12)
                db.execSQL("INSERT INTO chats (id, title, updatedAt) VALUES ('a','first',5), ('b','other',4), ('draft','',1)")
                db.execSQL("""INSERT INTO messages (id, chatId, role, text, thoughts, state, model, issue) VALUES
                    (1,'a','user','one','','done','',''),
                    (2,'b','user','two','','done','',''),
                    (3,'a','assistant','three','','done','model',''),
                    (4,'b','assistant','four','','done','image',''),
                    (5,'a','user','five','','done','','')""")
                db.execSQL("UPDATE messages SET imageGeneration=1, usage=? WHERE id=4",
                    arrayOf(Usage(charged = .05, requests = 1, exact = 1).encode()))
                db.execSQL("""INSERT INTO attachments (id,chatId,messageId,name,mime,bytes,hash)
                    VALUES ('pic','b',4,'file.png','image/png',42,'hash')""")
            }
            val upgraded = Room.databaseBuilder(app, KentoDb::class.java, name).build()
            try {
                val chats = upgraded.chats()
                assertEquals(listOf(5L, 3L, 1L), chats.recent("a", 10).first().map { it.id })
                assertEquals(listOf(null, 1L, 3L), chats.allMessages("a").map { it.parentId })
                assertEquals(listOf(4L, 2L), chats.context("b").map { it.id })
                assertEquals(4L, chats.conversation("b")?.leafId)
                assertNull(chats.conversation("draft")?.leafId)
                assertEquals("generated", upgraded.media().sent(4).single().origin)
                val row = upgraded.ledger().all().single()
                assertEquals("image", row.kind)
                assertEquals(.05, row.amount.charged, .0)
                assertEquals("legacy", row.priceSource)
                chats.delete("b")
                assertEquals(row, upgraded.ledger().all().single())
            } finally { upgraded.close() }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun editSwitchRetryCompareAndDeleteKeepExactActivePathsAndSummaries() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, KentoDb::class.java).build()
        try {
            val chats = db.chats()
            val c = "fork"
            suspend fun turn(q: String, a: String): Long {
                val reply = chats.start(c, q, "main", connectionId = "test")
                chats.checkpoint(reply, a, "", "done")
                return reply
            }
            val one = turn("q1", "a1")
            val two = turn("q2", "a2")
            val q1 = chats.promptFor(c, one)
            val q2 = chats.promptFor(c, two)
            chats.saveSummary(ChatSummary(c, one, "only the initial answer"))
            val fork = checkNotNull(chats.edit(c, q1.id, "changed", "model", "account"))
            assertEquals(1, chats.activateEdit(c, fork))
            assertFalse(chats.selectBranch(c, q1.id))
            chats.checkpoint(fork, "changed reply", "", "done")
            assertNull(chats.summary(c))
            assertEquals(listOf("changed reply", "changed"), chats.context(c).map { it.text })
            assertTrue(chats.selectBranch(c, q1.id))
            assertEquals(one, chats.summary(c)?.upToMessageId)
            assertEquals(listOf("a2", "q2", "a1", "q1"), chats.contextSince(c, 0).map { it.text })
            val retry = checkNotNull(chats.retryBranch(c, two, "fresh"))
            chats.checkpoint(retry, "replacement", "", "done")
            assertEquals(q2.id, chats.promptFor(c, retry).id)
            assertEquals("a2", chats.message(c, two)?.text)
            assertEquals(listOf(retry, q2.id, one, q1.id), chats.context(c).map { it.id })
            val variants = chats.compare(c, q2.id, listOf("p1" to "m", "p2" to "m"))
            assertFalse(chats.selectBranch(c, variants[1]))
            variants.forEachIndexed { index, id -> chats.checkpoint(id, "option$index", "", "done") }
            assertEquals(variants.first(), chats.conversation(c)?.leafId)
            assertEquals(listOf(two, retry) + variants, Branches(chats.nodes(c).first()).alternatives(two))
            assertTrue(chats.selectBranch(c, variants.last()))
            val continuation = turn("q3", "a3")
            assertEquals(listOf("a3", "q3", "option1", "q2", "a1", "q1"), chats.context(c).map { it.text })
            assertTrue(chats.deleteBranch(c, variants.last()))
            assertNull(chats.message(c, continuation))
            assertEquals(variants.first(), chats.conversation(c)?.leafId)
            assertFalse(chats.deleteBranch(c, q2.id))
            assertTrue(chats.selectBranch(c, fork))
            assertEquals(listOf("changed reply", "changed"), chats.context(c).map { it.text })
            assertTrue(chats.deleteBranch(c, chats.promptFor(c, fork).id))
            assertNotNull(chats.message(c, two))
            assertNull(chats.message(c, fork))
            assertNotNull(chats.summary(c))
        } finally { db.close() }
    }

    @Test fun archivedChatsStaySearchableAndLabelsAreSharedWithoutDuplicates() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, KentoDb::class.java).build()
        try {
            val chats = db.chats()
            listOf("a", "b").forEach { chat ->
                val reply = chats.start(chat, "needle example", "m")
                chats.checkpoint(reply, "ok", "", "done")
            }
            chats.organize("a", "Kento", listOf("test", "#TEST", "  another "))
            chats.organize("b", "kento", listOf("Test"))
            chats.pin("a", true)
            assertEquals("a", chats.history().first().first().id)
            assertTrue(checkNotNull(chats.conversation("a")).pinned)
            chats.pin("a", false)
            assertFalse(checkNotNull(chats.conversation("a")).pinned)
            assertEquals(1, chats.folders().first().size)
            assertEquals(2, chats.tags().first().size)
            assertEquals(3, chats.chatTags().first().size)
            chats.archive("b", true)
            assertEquals("a", chats.latest())
            assertEquals(setOf("b", "a"), chats.searchText("needle*").map { it.chatId }.toSet())
            chats.memoryMode("a", "off")
            assertTrue(db.memory().batch("a", 0).isEmpty())
            assertEquals(listOf("b"), db.memory().pending())
            chats.delete("a")
            assertEquals(1, chats.tags().first().size)
            chats.delete("b")
            assertTrue(chats.tags().first().isEmpty())
            assertTrue(chats.folders().first().isEmpty())
        } finally { db.close() }
    }

    @Test fun recallFiltersDisabledAndDeletedAssistantsBeforeReturningMessagesOrSummaries() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, KentoDb::class.java).build()
        try {
            val chats = db.chats()
            val quiet = AssistantProfile("quiet", "Quiet", memoryMode = "off")
            val book = ProfileBook(assistants = listOf(quiet))
            val reply = chats.start("private", "quartz marker_from_message", "m", assistantId = quiet.id)
            chats.checkpoint(reply, "ok", "", "done")
            chats.saveSummary(ChatSummary("private", reply, "quartz marker_from_summary"))
            suspend fun recall(settings: ProfileBook) = MemoryTools(db.memory(), access = MemoryPolicy(settings))
                .all().single().run(buildJsonObject { put("query", "quartz") }).text
            assertFalse(recall(book).contains("marker_from_"))
            assertFalse(recall(ProfileBook()).contains("marker_from_"))
            val allowed = book.copy(assistants = listOf(quiet.copy(memoryMode = "on")))
            assertTrue(recall(allowed).contains("marker_from_message"))
            assertTrue(recall(allowed).contains("marker_from_summary"))
            chats.memoryMode("private", "off")
            assertFalse(recall(allowed).contains("marker_from_"))
            chats.memoryMode("private", "on")
            assertTrue(recall(book).contains("marker_from_summary"))
        } finally { db.close() }
    }

    @Test fun interruptedComparisonReopensWithoutReplayOrDuplicateCharge() = runBlocking {
        val name = "interrupted-recovery-" + UUID.randomUUID()
        fun open() = Room.databaseBuilder(app, KentoDb::class.java, name).build()
        try {
            val original = open()
            val question: Long
            val siblings: List<Long>
            val charge: UsageEntry
            try {
                val chats = original.chats()
                val reply = chats.start("c", "Keep the only question", "m")
                chats.checkpoint(reply, "Existing answer", "", "done")
                question = chats.promptFor("c", reply).id
                siblings = chats.compare("c", question, listOf("alpha" to "first", "beta" to "second"))
                chats.checkpoint(siblings[0], "Saved prefix", "reasoning", "active")
                chats.checkpoint(siblings[1], "Finished before interruption", "", "done")
                charge = UsageEntry(connectionId = "alpha", modelId = "first", chatId = "c",
                    messageId = siblings.first(), kind = "chat", priceSource = "provider",
                    usage = Usage(requests = 1, exact = 1, charged = .125).encode())
                original.ledger().addAll(listOf(charge))
                assertTrue(runCatching { chats.start("c", "Accidental double tap", "m") }.isFailure)
            } finally { original.close() }
            val restored = open()
            try {
                val chats = restored.chats()
                repeat(2) { chats.recoverInterrupted() }
                val rows = chats.recent("c", 20).first()
                assertEquals(listOf(siblings[0], question), rows.map { it.id })
                assertEquals(listOf("stopped", "done"), rows.map { it.state })
                assertEquals(listOf("Saved prefix", "Keep the only question"), rows.map { it.text })
                assertEquals("reasoning", rows.first().thoughts)
                assertEquals("done", chats.message("c", siblings[1])?.state)
                val next = checkNotNull(chats.retryBranch("c", siblings[0], "m"))
                chats.checkpoint(next, "Retried by user", "", "done")
                assertEquals(question, chats.promptFor("c", next).id)
                assertEquals(1, chats.allMessages("c").count { it.role == "user" })
                assertEquals(listOf(charge), restored.ledger().all())
            } finally { restored.close() }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun coldReopenRemovesTemporaryRowsFilesAndLeavesOtherChatsAlone() = runBlocking {
        val name = "temporary-recovery-" + UUID.randomUUID()
        val root = File(app.cacheDir, name).apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = root }
        fun open() = Room.databaseBuilder(app, KentoDb::class.java, name).build()
        val attachment = Attachment(UUID.randomUUID().toString(), "private", name = "test.txt",
            mime = "text/plain", bytes = 4, hash = "test")
        val normal = attachment.copy(id = UUID.randomUUID().toString(), chatId = "other")
        try {
            val db = open()
            try {
                val chats = db.chats()
                val media = LocalMedia(context, db)
                for (file in listOf(attachment, normal)) {
                    chats.ensureChat(Conversation(file.chatId, "", 1, temporary = file == attachment))
                    media.file(file).writeText("test")
                    media.dao.add(listOf(file))
                    val id = chats.start(file.chatId, "unlisted " + file.chatId, "m")
                    chats.checkpoint(id, "done", "", "done")
                }
                assertEquals("other", chats.history().first().single().id)
                assertEquals("other", chats.searchText("unlisted*").single().chatId)
                assertEquals("other", db.memory().pending().single())
                assertTrue(db.memory().batch("private", 0).isEmpty())
                assertTrue(media.file(attachment).exists())
            } finally { db.close() }

            val restored = open()
            try {
                val media = LocalMedia(context, restored)
                restored.chats().recoverInterrupted()
                restored.chats().purgeTemporary()
                media.recover()
                assertNull(restored.chats().conversation("private"))
                assertTrue(restored.chats().allMessages("private").isEmpty())
                assertFalse(media.file(attachment).exists())
                assertTrue(media.file(normal).exists())
                assertEquals(listOf(normal.id), media.dao.files())
            } finally { restored.close() }
        } finally {
            app.deleteDatabase(name)
            root.deleteRecursively()
        }
    }
}
