package dev.kento.data.net

import dev.kento.data.settings.Settings
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException

class DiagnosticJourneyTest {
    private fun MockWebServer.account() = Settings(id = "diagnostic", provider = "custom", baseUrl = url("/v1").toString(),
        model = "demo", apiKey = "fixture-private-token")
    private val api = Provider(backoff = emptyList())
    @After fun clear() = RequestHistory.resetAll()

    @Test fun connectionCheckReadsOnlyTheCatalogueAndExplainsHttpOrHtmlFailures() = runBlocking {
        MockWebServer().use { server ->
            val s = server.account()
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"models-1"},{"id":"models-2"}]}"""))
            assertTrue("2" in api.check(s))
            for ((status,text) in listOf(401 to "bad key", 403 to "unsupported region", 404 to "missing route",
                429 to "rate_limit_exceeded", 524 to "gateway timeout")) {
                server.enqueue(MockResponse().setResponseCode(status).setBody(
                    """{"error":{"message":"$text fixture-private-token"}}"""))
                val message = api.check(s)
                assertTrue(message, "HTTP $status" in message)
                assertFalse("fixture-private-token" in message)
            }
            server.enqueue(MockResponse().setBody("<!DOCTYPE html><html>maintenance</html>"))
            val html = api.check(s)
            assertTrue(html, "веб-страница" in html || "web page" in html)
            assertEquals(7, server.requestCount)
            repeat(7) {
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("/v1/models", request.path)
            }
        }
    }

    @Test fun dnsAndTlsDiagnosticsDoNotNeedExternalTraffic() = runBlocking {
        val s = Settings(provider = "custom", baseUrl = "https://fixture.invalid/v1")
        val messages = mutableListOf<String>()
        for (fault in listOf(UnknownHostException("local"), SSLHandshakeException("local"))) {
            val client = OkHttpClient.Builder().addInterceptor { throw fault }.build()
            messages += Provider(client, backoff = emptyList()).check(s)
        }
        assertTrue("DNS" in messages.first())
        assertTrue("TLS" in messages.last())
    }

    @Test fun announcedRetryAfterIsBoundedAndQuotaFailuresAreNotRetryable() = runBlocking {
        MockWebServer().use { server ->
            val s = server.account()
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "9999")
                .setBody("""{"error":{"code":"rate_limit_exceeded"}}"""))
            server.enqueue(MockResponse().setResponseCode(429)
                .setBody("""{"error":{"code":"insufficient_quota"}}"""))
            suspend fun error() = runCatching {
                api.stream(s, listOf(Turn("user","test"))).toList()
            }.exceptionOrNull() as ProviderIssue
            assertEquals(MAX_RETRY_WAIT_MS, error().retryAfterMs)
            assertFalse(retryable(error()))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun nativeTimeoutReachesTheHttpCall() = runBlocking {
        MockWebServer().use { server ->
            val reads = java.util.concurrent.atomic.AtomicInteger(0)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                reads.set(chain.readTimeoutMillis())
                chain.proceed(chain.request())
            }.build()
            val s = server.account().copy(provider = "refuseless",
                compatibility = dev.kento.llm.Compatibility(timeoutSeconds = 10))
            server.enqueue(MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"OK\"}}]}\n\ndata: [DONE]\n\n"))
            val answer = Provider(client, backoff = emptyList()).stream(s, listOf(Turn("user", "example"))).toList()
            assertEquals("OK", answer.joinToString("") { it.text })
            assertEquals(10_000, reads.get())
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun aSilentSuccessDoesNotTriggerABillableReplay() = runBlocking {
        MockWebServer().use { server ->
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                chain.withReadTimeout(200, TimeUnit.MILLISECONDS).proceed(chain.request())
            }.build()
            server.enqueue(MockResponse().setBody("data: [DONE]\n\n").setBodyDelay(900, TimeUnit.MILLISECONDS))
            server.enqueue(MockResponse().setBody("data: [DONE]\n\n"))
            val failure = runCatching {
                Provider(client, backoff = listOf(0)).stream(server.account(), listOf(Turn("user","test"))).toList()
            }.exceptionOrNull()
            assertTrue(failure.toString(), failure is SocketTimeoutException)
            assertEquals(1, server.requestCount)
        }
    }
}
