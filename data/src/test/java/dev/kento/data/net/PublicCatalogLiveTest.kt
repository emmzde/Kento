package dev.kento.data.net

import dev.kento.data.settings.Settings
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Opt in with KENTO_VERIFY_PUBLIC_CATALOG=1. This test has no credential parameter and cannot call a model.
 * It uses the same Provider.models code as the connection editor. No redirects, POST, cookies or tokens.
 */
class PublicCatalogLiveTest {
    @Test fun openRouterAnonymousGetThroughProductionParser() = runBlocking {
        assumeTrue(System.getenv("KENTO_VERIFY_PUBLIC_CATALOG") == "1")
        val calls = AtomicInteger()
        val address = "https://openrouter.ai/api/v1"
        val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                check(calls.incrementAndGet() == 1)
                check(request.method == "GET" && request.url.toString() == "$address/models")
                check(request.body == null && request.url.query == null)
                check(listOf("Authorization", "Cookie", "X-API-Key", "X-Goog-Api-Key", "Proxy-Authorization")
                    .all { request.header(it) == null })
                chain.proceed(request)
            }.build()
        val account = Settings(id = "anonymous", provider = "openrouter", baseUrl = address, apiKey = "")
        val models = Provider(http, backoff = emptyList()).models(account)
        assertEquals(1, calls.get())
        assertTrue(models.isNotEmpty())
        assertTrue(models.all { it.id.isNotBlank() })
        assertEquals(models.size, models.map { it.id }.distinct().size)
        assertTrue(models.any { it.contextLength != null && it.tools == true && it.priceIn != null && it.priceOut != null })
        println("anonymous GET /api/v1/models: unique=" + models.size +
            ", prices=" + models.count { it.priceIn != null && it.priceOut != null } +
            ", declaredToolSupport=" + models.count { it.tools == true } +
            ", selectableEffort=" + models.count { it.efforts.isNotEmpty() })
    }
}
