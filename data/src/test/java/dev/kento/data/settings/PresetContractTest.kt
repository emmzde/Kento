package dev.kento.data.settings

import dev.kento.data.net.validBase
import dev.kento.llm.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PresetContractTest {
    @Test fun everyPresetHasAValidRouteAndUniqueProviderIdentifier() {
        val all = ConnectionPresets.popular + ConnectionPresets.others
        assertEquals(all.size, all.distinctBy { it.id }.size)
        for (preset in all) {
            val profile = preset.create()
            assertTrue(preset.id, validBase(profile.baseUrl))
            assertTrue(preset.id, preset.website.startsWith("https://"))
            assertTrue(profile.apiKey.isBlank())
            preset.compatibility.validate()
            val adapter = Adapter(profile.provider, profile.compatibility)
            val endpoint = adapter.target(profile.baseUrl, "demo")
            assertEquals(java.net.URI(profile.baseUrl).host, endpoint.host)
        }
    }

    @Test fun onlyLocalServersWorkWithoutAKey() {
        for (preset in ConnectionPresets.popular + ConnectionPresets.others)
            assertEquals(preset.id, preset.local, preset.create().configured)
        assertEquals("http://127.0.0.1:1337/v1", ConnectionPresets.get("jan").base)
    }

    @Test fun presetsHonorLocalCatalogueAndConstructOnlyTheirChosenWireFormat() {
        val client = OkHttpClient()
        MockWebServer().use { server ->
            server.start()
            for (preset in ConnectionPresets.others) {
                val adapter = Adapter(preset.id, preset.compatibility)
                val base = server.url("/v1").toString()
                server.enqueue(MockResponse().setBody("""{"data":[{"id":"demo","object":"model"}]}"""))
                val body = client.newCall(Request.Builder().url(adapter.check(base)).build()).execute()
                    .use { checkNotNull(it.body).string() }
                assertEquals("/v1/models", server.takeRequest().path)
                assertEquals(preset.id, "demo", adapter.models(Json.parseToJsonElement(body)).single().id)
                val payload = adapter.payload(LlmRequest("demo", listOf(Turn("user", "hello"))))
                assertEquals("demo", payload["model"]?.jsonPrimitive?.content)
                val path = adapter.target(base, "demo").encodedPath
                assertEquals(if (preset.id.startsWith("minimax")) "/v1/messages" else "/v1/chat/completions", path)
            }
        }
    }
}
