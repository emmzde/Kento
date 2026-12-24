package dev.kento.data.memory

import dev.kento.data.db.Message
import dev.kento.data.db.Conversation
import dev.kento.data.settings.AssistantProfile
import dev.kento.data.settings.ProfileBook
import dev.kento.data.media.MediaInput
import dev.kento.data.settings.Settings
import org.junit.Assert.*
import org.junit.Test

class BranchContextTest {
    private val account = Settings(id = "account", provider = "deepseek", model = "m", baseUrl = "https://one.invalid/v1")
    private val rows = listOf(
        Message(3, "c", "user", "Follow-up", parentId = 2),
        Message(2, "c", "assistant", "Public reply", "Private reasoning", model = "m",
            connectionId = "account", replay = account.historyReplay("native-signature"), parentId = 1),
        Message(1, "c", "user", "Original")
    )

    @Test fun assistantReplayAndReasoningNeverCrossConnectionOrModelBoundaries() {
        val s = account
        fun reply(settings: Settings) = assemble(rows, 3, emptyList(), settings, ContextRequest()).turns.single { it.role == "assistant" }
        val same = reply(s)
        assertEquals("native-signature", same.replay)
        assertEquals("Private reasoning", same.reasoning)
        for (target in listOf(s.copy(id = "other"), s.copy(model = "different"),
            s.copy(baseUrl = "https://different.invalid/v1"), s.copy(provider = "custom"),
            s.copy(compatibility = s.compatibility.copy(chatPath = "other/endpoint")))) {
            val transferred = reply(target)
            assertEquals("Public reply", transferred.content)
            assertEquals("", transferred.replay)
            assertEquals("", transferred.reasoning)
        }
    }

    @Test fun opaqueReplayEnvelopeDoesNotPersistHeadersKeysOrUnboundSignatures() {
        val s = account.copy(apiKey = "mock-token", compatibility = account.compatibility.copy(headers = mapOf("Extra" to "mock-header")))
        val envelope = s.historyReplay("opaque-signature")
        assertTrue(envelope.endsWith("opaque-signature"))
        assertFalse("mock-token" in envelope || "mock-header" in envelope || "one.invalid" in envelope)
        assertTrue(s.historyReplay("provider echoed mock-token").isEmpty())
        assertTrue(s.historyReplay("provider echoed mock-header").isEmpty())
        val bare = rows.map { if (it.role == "assistant") it.copy(replay = "unbound") else it }
        val reply = assemble(bare, 3, emptyList(), s, ContextRequest()).turns.single { it.role == "assistant" }
        assertTrue(reply.replay.isEmpty() && reply.reasoning.isEmpty())
    }

    @Test fun backgroundAndCrossChatLookupRespectAssistantOptOutAndMissingAssistants() {
        val assistant = AssistantProfile("disabled", "Local", memoryMode = "off")
        val row = Conversation("test", "", 1, assistantId = assistant.id)
        val policy = MemoryPolicy(ProfileBook(assistants = listOf(assistant)))
        assertTrue(policy.allowed(row.copy(assistantId = "")))
        assertFalse(policy.allowed(row))
        assertFalse(policy.allowed(null, assistant.id))
        assertFalse(policy.mayRecall(assistant.id, "inherit"))
        assertFalse(policy.allowed(row.copy(assistantId = "deleted")))
        assertFalse(policy.mayRecall("deleted", "inherit"))
        assertTrue(policy.allowed(row.copy(memoryMode = "on")))
        assertFalse(policy.allowed(row.copy(temporary = true, memoryMode = "on")))
    }

    @Test fun currentAndPreviousPdfStayWithTheirUserMessages() {
        val attachment = MediaInput("", emptyList(), files = listOf("data:application/pdf;base64,QUJD"), pdfPages = 1)
        val previous = attachment.copy(files = listOf("data:application/pdf;base64,Q0JB"))
        val request = ContextRequest(media = attachment, previousMedia = 1L to previous)
        val turns = assemble(rows, 3, emptyList(), Settings(), request).turns.filter { it.role != "system" }
        assertEquals(listOf("user", "assistant", "user"), turns.map { it.role })
        assertEquals(previous.files, turns.first().files)
        assertTrue(turns[1].files.isEmpty())
        assertEquals(attachment.files, turns.last().files)
    }
}
