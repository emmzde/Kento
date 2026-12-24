package dev.kento.data.settings

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

/** The interceptor checks the actual request, then sends it only to a local HTTP fixture. */
class ReleaseHttpContractTest {
    @Test fun anonymousStableLookupAndFailureCasesAreBounded() {
        MockWebServer().use { server ->
            server.start()
            val transport = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS)
                .followRedirects(false).followSslRedirects(false)
                .addInterceptor { chain ->
                    val req = chain.request()
                    assertEquals("GET", req.method)
                    assertEquals("https://api.github.com/repos/emmzde/Kento/releases/latest", req.url.toString())
                    assertEquals(setOf("Accept"), req.headers.names())
                    assertEquals("application/vnd.github+json", req.header("Accept"))
                    assertNull(req.body)
                    chain.proceed(req.newBuilder().url(server.url(req.url.encodedPath)).build())
                }.build()
            val apk = "https://github.com/emmzde/Kento/releases/download/v1.1.0/Kento.apk"
            val raw = """{"tag_name":"v1.1.0","prerelease":false,"body":"Example notes","assets":[{"name":"Kento.apk","browser_download_url":"$apk"}]}"""
            server.enqueue(MockResponse().setBody(raw))
            val (cached, info) = ReleaseCheck.latest(transport)
            assertEquals(raw, cached)
            assertEquals("Example notes", info.notes)
            assertTrue(info.newerThan("1.0.0"))
            assertEquals(apk, info.apk)
            for (response in listOf(
                MockResponse().setResponseCode(503),
                MockResponse().setResponseCode(302).setHeader("Location", server.url("/other")),
                MockResponse().setBody(raw.replace("false", "true")),
                MockResponse().setBody(raw + " ".repeat(512 * 1024)),
                MockResponse().setBody("not a release")
            )) {
                server.enqueue(response)
                val error = runCatching { ReleaseCheck.latest(transport) }.exceptionOrNull()
                assertTrue(error is IllegalArgumentException || error is IllegalStateException)
            }
            assertEquals(6, server.requestCount)
        }
    }
}
