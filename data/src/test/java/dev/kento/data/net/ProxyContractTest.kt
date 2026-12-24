package dev.kento.data.net

import dev.kento.data.settings.Settings
import dev.kento.llm.ConnectionProxy
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The whole network is loopback. A reserved .invalid hostname is passed only to the test SOCKS peer. */
class ProxyContractTest {
    @Test fun httpAuthenticatesOnlyAfterChallengeAndRejectsRepeatedChallenges() = runBlocking {
        MockWebServer().use { proxy ->
            val settings = Settings(provider = "custom", apiKey = "fixture-key", baseUrl = "http://127.0.0.1:1/v1",
                proxy = ConnectionProxy("http", "127.0.0.1", proxy.port, "unit-user", "unit-password"))
            fun challenge() = MockResponse().setResponseCode(407).setHeader("Proxy-Authenticate", "Basic realm=\"local\"")
            proxy.enqueue(challenge())
            proxy.enqueue(MockResponse().setBody("""{"data":[{"id":"fixture"}]}"""))
            val api = Provider(backoff = emptyList())
            assertEquals("fixture", api.models(settings).single().id)
            val first = proxy.takeRequest()
            val second = proxy.takeRequest()
            assertTrue(first.requestLine.startsWith("GET http://127.0.0.1:1/v1/models "))
            assertNull(first.getHeader("Proxy-Authorization"))
            assertEquals(Credentials.basic("unit-user", "unit-password"), second.getHeader("Proxy-Authorization"))
            assertEquals("Bearer fixture-key", second.getHeader("Authorization"))
            repeat(2) { proxy.enqueue(challenge()) }
            val error = runCatching { api.models(settings) }.exceptionOrNull() as ProviderIssue
            assertEquals("proxy_auth", error.code)
            assertEquals(4, proxy.requestCount)
            assertFalse("unit-password" in diagnostic(settings, error))
        }
    }

    @Test fun socksAuthAndRemoteNameResolutionArePrivateToOneConnection() {
        val local = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, local).use { listener ->
            listener.soTimeout = 5_000
            val peer = FutureTask {
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val from = DataInputStream(socket.getInputStream())
                    val to = socket.getOutputStream()
                    fun read(n: Int) = ByteArray(n).also(from::readFully)
                    fun field() = read(from.readUnsignedByte()).toString(Charsets.UTF_8)
                    assertArrayEquals(byteArrayOf(5, 1, 2), read(3))
                    to.write(byteArrayOf(5, 2))
                    assertEquals(1, from.readUnsignedByte())
                    assertEquals("unit-user", field())
                    assertEquals("unit-password", field())
                    to.write(byteArrayOf(1, 0))
                    assertArrayEquals(byteArrayOf(5, 1, 0, 3), read(4))
                    assertEquals("model.invalid", field())
                    assertEquals(11434, from.readUnsignedShort())
                    to.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 1, 2))
                    val headers = from.bufferedReader().lineSequence().takeWhile(String::isNotEmpty).toList()
                    assertEquals("GET /api/tags HTTP/1.1", headers.first())
                    assertFalse(headers.any { it.startsWith("Proxy-Authorization:") })
                    to.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
                }
            }
            thread(isDaemon = true, name = "Test SOCKS server") { peer.run() }
            val original = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
            val scoped = original.forConnection(ConnectionProxy("socks5", "127.0.0.1", listener.localPort, "unit-user", "unit-password"))
            val request = Request.Builder().url("http://model.invalid:11434/api/tags").build()
            val body = runCatching { scoped.newCall(request).execute().use { it.body?.string() } }
            peer.get(6, TimeUnit.SECONDS)
            assertEquals("OK", body.getOrThrow())
            assertNotSame(original.socketFactory, scoped.socketFactory)
            assertNotSame(original.dns, scoped.dns)
        }
    }
}
