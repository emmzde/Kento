package dev.kento.app

import android.os.Process
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.kento.data.db.Attachment
import dev.kento.data.db.Conversation
import dev.kento.data.db.UsageEntry
import dev.kento.data.net.Usage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * Two separate instrumentation launches (-e chatRestart prepare, then -e chatRestart restore).
 * Force-stop the QA package between them. No manual cleanup or recovery is invoked before the assertions.
 */
class ChatRestartBoundaryTest {
    @Test fun recoverInterruptedAnswersAndEraseTemporaryFiles() = runBlocking {
        val phase = InstrumentationRegistry.getArguments().getString("chatRestart")
        assumeTrue(phase == "prepare" || phase == "restore")
        val app = ApplicationProvider.getApplicationContext<TestApp>()
        check(app.packageName == "dev.kento.app.qa")
        val marker = File(app.filesDir, "qa-chat-restart.fixture")
        val restoring = phase == "restore"
        val previous = if (restoring) marker.readLines() else emptyList()
        val seed = if (restoring) UUID.fromString(previous[0]).toString() else UUID.randomUUID().toString()
        fun id(label: String) = UUID.nameUUIDFromBytes("$seed:$label".toByteArray()).toString()
        val normal = id("normal")
        val temporary = id("temporary")
        val attachment = Attachment(id("file"), temporary, name = "qa.txt", mime = "text/plain", bytes = 4, hash = seed)
        val chats = app.db
        val ledger = app.database.ledger()
        val receipt = id("receipt")
        val file = app.media.file(attachment)
        var prepared = false
        try {
            if (restoring) assertNotEquals("Expected a distinct app process", previous[1].toInt(), Process.myPid())
            // The same deferred startup task awaited by MainActivity. Do not call individual cleanup DAOs here.
            withTimeout(30_000L) { app.recovery.await() }
            if (!restoring) {
                check(!marker.exists()) { "Run the restore phase of the previous fixture first" }
                val reply = chats.start(normal, "Preserved question", "fixture")
                chats.checkpoint(reply, "Partial answer", "Thought fragment", "active")
                val usage = Usage(requests = 1, exact = 1, charged = .125)
                chats.addUsage(reply, usage)
                ledger.addAll(listOf(UsageEntry(id = receipt, connectionId = "qa", modelId = "fixture",
                    chatId = normal, messageId = reply, kind = "chat", usage = usage.encode(), priceSource = "provider")))
                chats.ensureChat(Conversation(temporary, "", System.currentTimeMillis(), temporary = true))
                file.writeText("test")
                app.media.dao.add(listOf(attachment))
                val hidden = chats.start(temporary, "Do not restore this chat", "fixture")
                chats.checkpoint(hidden, "Private partial answer", "", "active")
                assertTrue(file.isFile)
                assertEquals("active", chats.message(normal, reply)?.state)
                assertEquals(2, chats.allMessages(temporary).size)
                assertEquals(1, ledger.forChat(normal).size)
                marker.writeText(listOf(seed, Process.myPid().toString(), reply.toString()).joinToString("\n"))
                prepared = true
            } else {
                val reply = previous[2].toLong()
                assertNull(chats.conversation(temporary))
                assertTrue(chats.allMessages(temporary).isEmpty())
                assertFalse(attachment.id in app.media.dao.files())
                assertFalse(file.exists())
                val rows = chats.recent(normal, 10).first()
                assertEquals(listOf("Partial answer", "Preserved question"), rows.map { it.text })
                assertEquals(reply, rows.first().id)
                assertEquals("Thought fragment", rows.first().thoughts)
                assertEquals("stopped", rows.first().state)
                assertEquals(.125, Usage.decode(rows.first().usage).charged, 0.0)
                val charge = ledger.forChat(normal).single()
                assertEquals(receipt, charge.id)
                assertEquals(reply, charge.messageId)
                assertEquals(.125, charge.amount.charged, 0.0)
            }
        } finally {
            if (!prepared) {
                chats.delete(normal)
                chats.delete(temporary)
                app.database.openHelper.writableDatabase.execSQL("DELETE FROM usage_ledger WHERE id=?", arrayOf(receipt))
                if (file.exists()) file.delete()
                if (restoring) marker.delete()
            }
        }
        Unit
    }
}
