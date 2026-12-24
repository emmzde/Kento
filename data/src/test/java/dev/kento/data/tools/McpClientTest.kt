package dev.kento.data.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

/** All traffic is to a local MockWebServer with opaque test-only values. */
class McpClientTest {
    private val schema = buildJsonObject { put("type", "object") }
    private val spec = McpTool("notes.add", "Write a note", schema, enabled = true)
    private fun server(mock: MockWebServer) = McpServer(url = mock.url("/mcp").toString(),
        label = "Local fixture", headers = mapOf("Authorization" to "Bearer opaque-fixture"), enabled = true, tools = listOf(spec))

    private fun rpc(id: Int, result: String) = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
    private fun start(mock: MockWebServer) {
        mock.enqueue(rpc(1, """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}}}""")
            .setHeader("MCP-Session-Id", "mock-session"))
        mock.enqueue(MockResponse().setResponseCode(202))
    }

    @Test fun initializesOncePaginatesListsAndSafelyReadsStreamableHttpResults() = runBlocking {
        MockWebServer().use { mock ->
            start(mock)
            mock.enqueue(rpc(2, """{"tools":[{"name":"books.list","description":"Read books","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true}}],"nextCursor":"cursor1"}"""))
            mock.enqueue(rpc(3, """{"tools":[{"name":"notes.add","description":"Write a note","inputSchema":{"type":"object"}}]}"""))
            mock.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(": ready\n\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\n" +
                    "data: {\"jsonrpc\":\"2.0\",\"id\":4,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"created opaque-fixture\"}]}}\n\n"))
            val config = server(mock)
            val client = McpClient(config)
            val tools = client.listTools()
            assertEquals(listOf("books.list", "notes.add"), tools.map { it.name })
            assertTrue(tools.first().readOnly)
            assertFalse(tools.last().readOnly)
            assertTrue(tools.none { it.enabled })
            assertTrue(client.chatTool(spec).writes)
            assertEquals("created [redacted]", client.call(spec, buildJsonObject { put("name", "one") }))
            val requests = List(5) { checkNotNull(mock.takeRequest(1, TimeUnit.SECONDS)) }
            assertTrue(requests.all { it.path == "/mcp" && it.getHeader("Authorization") == "Bearer opaque-fixture" })
            assertNull(requests.first().getHeader("MCP-Session-Id"))
            assertTrue(requests.drop(1).all { it.getHeader("MCP-Session-Id") == "mock-session" &&
                it.getHeader("MCP-Protocol-Version") == "2025-06-18" })
            val bodies = requests.map { Json.parseToJsonElement(it.body.readUtf8()).jsonObject }
            assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/list", "tools/call"),
                bodies.map { it.text("method") })
            assertFalse(bodies[1].containsKey("id"))
            assertEquals("cursor1", bodies[3].getValue("params").jsonObject.text("cursor"))
            assertEquals("notes.add", bodies.last().getValue("params").jsonObject.text("name"))
            assertEquals("one", bodies.last().getValue("params").jsonObject.getValue("arguments").jsonObject.text("name"))
        }
    }

    @Test fun refusesErrorRepliesInvalidIdsAndDoesNotReplayAnInterruptedAction() = runBlocking {
        MockWebServer().use { mock ->
            start(mock)
            mock.enqueue(rpc(2, """{"isError":true,"content":[{"type":"text","text":"private error"}]}"""))
            mock.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":3,"error":{"code":-32601,"message":"private error"}}"""))
            mock.enqueue(rpc(900, """{"content":[]}"""))
            mock.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val client = McpClient(server(mock))
            val errors = (1..4).map { runCatching { client.call(spec, schema) }.exceptionOrNull() }
            assertTrue(errors.first() is ToolRefusal)
            assertTrue(errors.drop(1).all { it is IOException })
            assertTrue(errors.none { it?.message.orEmpty().contains("private error") })
            assertEquals(6, mock.requestCount)
        }
    }

    @Test fun rejectsIncompatibleVersionsDuplicateToolsAndUnexpectedRedirects() = runBlocking {
        MockWebServer().use { mock ->
            mock.enqueue(rpc(1, """{"protocolVersion":"1999-01-01"}"""))
            start(mock)
            mock.enqueue(rpc(2, """{"tools":[{"name":"one","inputSchema":{"type":"object"}},{"name":"one","inputSchema":{"type":"object"}}]}"""))
            mock.enqueue(MockResponse().setResponseCode(302).setHeader("Location", mock.url("/elsewhere")))
            repeat(3) { assertTrue(runCatching { McpClient(server(mock)).listTools() }.isFailure) }
            assertEquals(5, mock.requestCount)
        }
    }

    @Test fun grantsBelongToOneEndpointAndCannotComeFromABackup() = runBlocking {
        MockWebServer().use { mock ->
            val saved = server(mock)
            saved.validate()
            val name = saved.qualified(spec)
            val config = ToolSettings(mapOf(name to ToolPermission.Allow), servers = listOf(saved))
            assertTrue(name.matches(Regex("[a-zA-Z0-9_-]{1,64}")))
            assertEquals(name, saved.copy(label = "Rename").qualified(spec))
            assertNotEquals(name, saved.copy(url = mock.url("/different").toString()).qualified(spec))
            assertNotEquals(name, saved.qualified(spec.copy(name = "notes_add")))
            assertTrue("opaque-fixture" in config.secrets())
            assertFalse(Json.encodeToString(config.forBackup()).contains("opaque-fixture"))
            assertFalse(config.forBackup().servers.single().enabled)
            assertEquals(ToolPermission.Ask, config.forBackup().permission(name, true))
            listOf(saved.copy(url = "https://example.test/mcp?secret=test"), saved.copy(headers = mapOf("Cookie" to "unused")),
                saved.copy(headers = mapOf("Host" to "unused")), saved.copy(headers = mapOf("MCP-Session-ID" to "unused")),
                saved.copy(url = "http://192.168.1.2/mcp")).forEach {
                assertTrue(runCatching { it.validate() }.isFailure)
            }
            assertTrue(runCatching { McpClient(saved.copy(enabled = false)).call(spec, schema) }.isFailure)
            assertTrue(runCatching { McpClient(saved).call(spec.copy(enabled = false), schema) }.isFailure)
            assertEquals(0, mock.requestCount)
        }
    }

    private val redirect = "dev.kento.oauth://kento/mcp"

    @Test fun changingAccountOrSchemaDiscardsPermanentGrantsEvenAfterARefresh() {
        val old = McpServer(url = "https://fixture.invalid/mcp", label = "Fixture", enabled = true,
            headers = mapOf("Authorization" to "Bearer old-fixture"), tools = listOf(spec))
        val name = old.qualified(spec)
        val current = ToolSettings(mapOf(name to ToolPermission.Allow), servers = listOf(old))
        val next = old.withAuthorization(headers = mapOf("Authorization" to "bearer new-fixture"))
        assertFalse(next.enabled)
        assertTrue(next.tools.isEmpty())
        assertTrue("new-fixture" in next.secrets())
        val refreshed = next.copy(tools = listOf(spec), enabled = true)
        assertEquals(ToolPermission.Ask, current.saveServer(refreshed).permission(name, true))
        assertEquals(ToolPermission.Ask, current.saveServer(old.copy(tools = listOf(spec.copy(
            description = "Different action")))).permission(name, true))
        assertEquals(ToolPermission.Allow, current.saveServer(old.copy(label = "Only a name")).permission(name, true))
    }
    private fun metadata(issuer: String, tokenHost: String = issuer) = MockResponse().setBody("""
        {"issuer":"$issuer","code_challenge_methods_supported":["S256"],
         "authorization_endpoint":"$issuer/authorize","token_endpoint":"$tokenHost/token"}
    """.trimIndent())

    @Test fun pkceBindsAOneTimeCodeToStateRedirectIssuerAndTheMcpResource() = runBlocking {
        MockWebServer().use { mock ->
            val issuer = mock.url("/tenant").toString()
            val resource = mock.url("/mcp").toString()
            mock.enqueue(metadata(issuer))
            mock.enqueue(MockResponse().setBody("""{"token_type":"Bearer","access_token":"fake-authorization","expires_in":300}"""))
            val flow = McpOAuth.begin(resource, issuer, "public-client", redirect, "read")
            val authorize = flow.authorization.toHttpUrl()
            assertEquals("S256", authorize.queryParameter("code_challenge_method"))
            assertEquals(resource, authorize.queryParameter("resource"))
            assertEquals(redirect, authorize.queryParameter("redirect_uri"))
            assertNull(authorize.queryParameter("code_verifier"))
            val state = checkNotNull(authorize.queryParameter("state"))
            val callback = "$redirect?code=fixture&state=$state"
            assertTrue(runCatching { flow.exchange(callback + "&state=extra") }.isFailure)
            assertTrue(runCatching { flow.exchange(callback + "&iss=other") }.isFailure)
            assertTrue(runCatching { flow.exchange(callback.replace("kento/mcp", "other/mcp")) }.isFailure)
            assertEquals(1, mock.requestCount)
            val token = flow.exchange(callback)
            assertEquals(resource, token.resource)
            assertEquals("fake-authorization", token.accessToken)
            assertTrue(token.until > System.currentTimeMillis())
            assertTrue(runCatching { flow.exchange(callback) }.isFailure)
            assertEquals(2, mock.requestCount)
            assertEquals("/.well-known/oauth-authorization-server/tenant", mock.takeRequest().path)
            val post = mock.takeRequest()
            assertEquals("/tenant/token", post.path)
            val fields = ("https://fixture.invalid/?" + post.body.readUtf8()).toHttpUrl()
            val verifier = checkNotNull(fields.queryParameter("code_verifier"))
            val hash = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
            assertEquals(authorize.queryParameter("code_challenge"), Base64.getUrlEncoder().withoutPadding().encodeToString(hash))
            assertEquals(resource, fields.queryParameter("resource"))
            val config = server(mock).copy(headers = emptyMap(), oauth = token)
            config.validate()
            assertTrue(runCatching { config.copy(url = mock.url("/other").toString()).validate() }.isFailure)
            assertTrue(config.secrets().contains("fake-authorization"))
            start(mock)
            mock.enqueue(rpc(2, """{"tools":[]}"""))
            assertTrue(McpClient(config).listTools().isEmpty())
            assertEquals("Bearer fake-authorization", mock.takeRequest().getHeader("Authorization"))
        }
    }

    @Test fun aDifferentTokenHostCannotReceiveTheVerifier() = runBlocking {
        MockWebServer().use { mock ->
            val issuer = mock.url("/tenant").toString()
            mock.enqueue(metadata(issuer, "https://other.invalid"))
            assertTrue(runCatching { McpOAuth.begin(server(mock).url, issuer, "client", redirect) }.isFailure)
            assertEquals(1, mock.requestCount)
        }
    }
}
