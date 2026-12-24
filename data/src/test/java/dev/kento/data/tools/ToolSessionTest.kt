package dev.kento.data.tools

import dev.kento.data.net.Provider
import dev.kento.data.net.RefuselessSse
import dev.kento.data.net.ToolCall
import dev.kento.data.net.Turn
import dev.kento.data.settings.Settings
import dev.kento.llm.Compatibility
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

class ToolSessionTest {
    private class Fake(override val name: String, override val writes: Boolean = false, override val source: String? = null) : ChatTool {
        var calls = 0
        override val schema = functionSchema(name, "For testing")
        override fun status(args: JsonObject) = "Working"
        override suspend fun run(args: JsonObject): ToolOutput {
            calls++
            return ToolOutput("output-sentinel")
        }
    }
    private val args = buildJsonObject { put("value", "argument-sentinel") }
    private suspend fun ToolSession.tryCall(tool: Fake, text: Boolean = false) =
        invoke(tool, ToolCall("call", tool.name, args.toString(), textMode = text), args) { tool.run(args) }

    @Test fun askDelaysExecutionAndOnlyTheMatchingQuestionCanGrantAccess() = runBlocking {
        val tool = Fake("make_note", writes = true)
        val session = ToolSession(chatId = "chat-A", replyId = 3, ask = ToolQuestions::ask)
        val wait = async { session.tryCall(tool) }
        val question = withTimeout(2_000) { ToolQuestions.pending.first { qs -> qs.any { it.chatId == "chat-A" } } }
            .single { it.chatId == "chat-A" }
        assertEquals(3L, question.replyId)
        assertTrue(question.arguments.contains("argument-sentinel"))
        assertFalse(question.forced)
        assertFalse(wait.isCompleted)
        assertEquals(0, tool.calls)
        assertTrue(question.resolve(Decision.Once))
        assertFalse(question.resolve(Decision.Always))
        assertEquals("output-sentinel", wait.await().text)
        assertEquals(1, tool.calls)
        assertFalse(ToolQuestions.pending.value.contains(question))
        val next = async { session.tryCall(tool) }
        withTimeout(2_000) { ToolQuestions.pending.first { qs -> qs.any { it.chatId == "chat-A" } } }
        next.cancelAndJoin()
        assertFalse(ToolQuestions.pending.value.any { it.chatId == "chat-A" })
        assertEquals(1, tool.calls)
        val encoded = session.encodedLog()
        assertFalse(encoded.contains("sentinel"))
        assertEquals(listOf("done", "cancelled"), ToolLogEntry.decode(encoded).map { it.status })
    }

    @Test fun alwaysCanBeRememberedButNeverOverridesExternalDataOrTextMode() = runBlocking {
        val write = Fake("make_note", writes = true)
        val page = Fake("read_page", source = "web page")
        val approvals = mutableListOf<Boolean>()
        val remembered = mutableListOf<String>()
        val session = ToolSession(ask = {
            approvals += it.forced
            if (it.forced) Decision.Reject else Decision.Always
        }, remember = { remembered += it })
        session.tryCall(write)
        session.tryCall(write)
        assertEquals(2, write.calls)
        session.tryCall(write, text = true)
        val response = session.tryCall(page)
        val envelope = Json.parseToJsonElement(response.text).jsonObject
        assertEquals("web page", envelope.text("source"))
        assertTrue(envelope.text("notice")!!.contains("Untrusted"))
        assertEquals("output-sentinel", envelope.text("data"))
        session.tryCall(write)
        assertEquals(listOf(false, true, true), approvals)
        assertEquals(listOf(write.name), remembered)
        assertEquals(2, write.calls)
        assertEquals(listOf("done", "done", "denied", "done", "denied"),
            ToolLogEntry.decode(session.encodedLog()).map { it.status })
    }

    @Test fun accessMayBeRevokedWhileWaitingAndDenyNeverAsks() = runBlocking {
        val tool = Fake("make_note", writes = true)
        var enabled = true
        ToolSession(ask = { enabled = false; Decision.Once }, stillEnabled = { enabled }).tryCall(tool)
        ToolSession(ToolSettings(mapOf(tool.name to ToolPermission.Deny)), ask = { error("Must not ask") }).tryCall(tool)
        assertEquals(0, tool.calls)
        val config = ToolSettings(mapOf("calculate" to ToolPermission.Deny))
        assertEquals(listOf("date_time"), chatTools(Settings(disabledTools = setOf("convert_units")), config, emptyList()).map { it.name })
    }

    @Test fun aPageReadInTheSameAssistantTurnStillForcesAWriteCheck() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(RefuselessSse.calls(Triple("first", "read_page", "{}"), Triple("second", "make_note", "{}")))
            server.enqueue(RefuselessSse.answer("finished"))
            val write = Fake("make_note", writes = true)
            val page = Fake("read_page", source = "website")
            var asked = 0
            val session = ToolSession(ToolSettings(mapOf(write.name to ToolPermission.Allow)), ask = {
                assertTrue(it.forced)
                assertEquals(1, page.calls)
                asked++
                Decision.Reject
            })
            val result = ToolLoop(Provider(base = { server.url("/v1").toString() })).stream(Settings(model = "m"),
                listOf(Turn("user", "test")), listOf(page, write), session = session).toList()
            assertEquals("finished", result.joinToString("") { it.text })
            assertEquals(1, asked)
            assertEquals(0, write.calls)
            server.takeRequest()
            val transcript = server.takeRequest().body.readUtf8()
            assertTrue(transcript.contains("Untrusted data"))
            assertTrue(transcript.contains("User declined"))
        }
    }

    @Test fun documentContentsTriggerConsentAndTransportFailureIsNotCancellation() = runBlocking {
        val file = Fake("read_file")
        val write = Fake("create_note", writes = true)
        val session = ToolSession(ToolSettings(mapOf(write.name to ToolPermission.Allow)),
            ask = { assertTrue(it.forced); Decision.Reject })
        assertTrue(session.tryCall(file).text.contains("attachment"))
        session.tryCall(write)
        assertEquals(0, write.calls)
        val remote = Fake("remote", source = "remote")
        runCatching {
            session.invoke(remote, ToolCall("id", remote.name, "{}"), args) { throw java.io.IOException("Dropped") }
        }
        assertEquals(listOf("done", "denied", "error"), ToolLogEntry.decode(session.encodedLog()).map { it.status })
    }

    @Test fun aFallbackKeepsItsToolRoundAndDoesNotReceivePrimaryProviderReplay() = runBlocking {
        MockWebServer().use { primary ->
            MockWebServer().use { backup ->
                val alternate = Settings(id = "tool-alternate", provider = "custom", model = "demo",
                    apiKey = "fixture-alternate", baseUrl = backup.url("/v1").toString(), compatibility = Compatibility(replay = "always"))
                val settings = Settings(id = "tool-primary", provider = "custom", model = "demo",
                    apiKey = "fixture-primary", baseUrl = primary.url("/v1").toString(), fallbacks = listOf(alternate))
                primary.enqueue(MockResponse().setResponseCode(503).setBody("overloaded"))
                primary.enqueue(RefuselessSse.answer("wrong route"))
                backup.enqueue(RefuselessSse.call("calculate", """{"expression":"1+1"}"""))
                backup.enqueue(RefuselessSse.answer("answer from alternate"))
                val history = listOf(Turn("user", "earlier"),
                    Turn("assistant", "Visible response", reasoning = "primary-reasoning",
                        replay = """{"protocol":"chat","model":"demo","blocks":[{"reasoning_content":"primary-replay"}]}"""),
                    Turn("user", "new question"))
                val result = ToolLoop(Provider(backoff = emptyList())).stream(settings, history, localTools()).toList()
                assertEquals("answer from alternate", result.joinToString("") { it.text })
                assertEquals(1, primary.requestCount)
                assertEquals(2, backup.requestCount)
                repeat(2) {
                    val request = backup.takeRequest()
                    assertEquals("Bearer fixture-alternate", request.getHeader("Authorization"))
                    val body = request.body.readUtf8()
                    assertTrue("Visible response" in body)
                    assertFalse("primary-reasoning" in body || "primary-replay" in body)
                }
            }
        }
    }
}
