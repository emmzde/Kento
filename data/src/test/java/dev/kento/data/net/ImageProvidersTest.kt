package dev.kento.data.net

import dev.kento.data.settings.ImageEndpoint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class ImageProvidersTest {
    @Test fun capabilitiesIncludeTheMinimumReferenceCountAndInvalidRatesAreNotQuoted() {
        val two = imageCatalog("openrouter", """{"data":[{"id":"merge",
            "supported_parameters":{"input_references":{"min":2,"max":3}}}]}""").single()
        assertFalse(two.accepts(0)); assertFalse(two.accepts(1))
        assertTrue(two.accepts(2)); assertTrue(two.accepts(3)); assertFalse(two.accepts(4))
        val broken = imageCatalog("""{"data":[{"id":"bad-price","price_per_image_usd":"NaN"}]}""").single()
        assertNull(broken.priceUsd)
        assertNull(broken.priceText(0))
    }
    @get:Rule val temp = TemporaryFolder()
    private val pixel = byteArrayOf(1, 2, 3)
    private val prompt = "Фон \"синий\"\nлинии"
    private val client = ImageApi(OkHttpClient())
    private fun MockWebServer.endpoint(provider: String) =
        ImageEndpoint(apiKey = "fixture-only", provider = provider, baseUrl = url("/v1").toString(), connectionId = provider)
    private fun MockWebServer.request() = checkNotNull(takeRequest(3, TimeUnit.SECONDS))
    private fun MockWebServer.reply(json: String) = enqueue(MockResponse().setBody(json))
    private fun reference() = ImageReference(temp.newFile("ref.png").apply { writeBytes(pixel) }, "image/png")
    private fun output() = temp.newFile("image.out")
    private fun File.checkBytes() = assertArrayEquals(pixel, readBytes())

    @Test fun curatedRatesRequireTheExactNativeHostAndCountAllModalities() {
        val google = ImageEndpoint(provider = "gemini", baseUrl = "https://generativelanguage.googleapis.com/v1beta")
        val gemini = ImageModel("gemini-2.5-flash-image")
        val counts = Json.parseToJsonElement("""{"promptTokenCount":80,"candidatesTokenCount":1300,
            "thoughtsTokenCount":10,"candidatesTokensDetails":[{"modality":"IMAGE","tokenCount":1290},{"modality":"TEXT","tokenCount":10}]}""").jsonObject
        val usage = imageUsage(google, gemini, 0, null, counts, null)
        assertEquals(80L, usage.input)
        assertEquals(1310L, usage.output)
        assertFalse(usage.precise)
        assertEquals(0, usage.unpriced)
        assertEquals((80 * .3 + 1290 * 30 + 20 * 2.5) / 1_000_000, usage.estimated, 1e-12)
        assertTrue(google.imageRateSource(gemini.id).contains("2026-12-13"))
        val gateway = google.copy(baseUrl = "https://example.invalid/v1")
        assertEquals(1, imageUsage(gateway, gemini, 0, null, counts, null).unpriced)
        assertEquals(1, imageUsage(google, ImageModel("new-image"), 0, null, counts, null).unpriced)
        assertEquals(1, imageUsage(google, gemini, 0, null, null, null).unpriced)
        val openai = ImageEndpoint(provider = "openai", baseUrl = "https://api.openai.com/v1")
        val rates = Json.parseToJsonElement("""{"input_tokens":50,"output_tokens":400,
            "input_tokens_details":{"text_tokens":10,"image_tokens":40}}""").jsonObject
        val image = imageUsage(openai, ImageModel("gpt-image-2.6-sunburst"), 1, rates, null, null)
        assertEquals((10 * 5 + 40 * 8 + 400 * 30) / 1_000_000.0, image.estimated, 1e-12)
        assertFalse(image.precise)
    }

    @Test fun costIsRecordedOnceEvenWhenTheImageIsInvalid() = runBlocking {
        MockWebServer().use { server ->
            val endpoint = server.endpoint("openrouter")
            val rates = mutableListOf<Usage>()
            server.reply("""{"data":[{"b64_json":"!"}],"usage":{"cost":0.013,"prompt_tokens":3,"completion_tokens":250}}""")
            val failure = runCatching {
                client.create(endpoint, ImageModel("test"), prompt, emptyList(), output()) { rates += it }
            }.exceptionOrNull()
            assertTrue(failure is ProviderIssue)
            assertEquals(0.013, rates.single().charged, 1e-12)
            assertTrue(rates.single().precise)
            assertEquals(250L, rates.single().output)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun openAiCatalogPromptAndMultipartEdit() = runBlocking {
        MockWebServer().use { server ->
            val endpoint = server.endpoint("openai")
            server.reply("""{"data":[{"id":"gpt-image-1"},{"id":"gpt-4.1"}]}""")
            val model = client.models(endpoint).single()
            assertTrue(model.accepts(16)); assertFalse(model.accepts(17))
            assertEquals("/v1/models", server.request().path)
            val file = output()
            server.reply("""{"data":[{"b64_json":"AQID"}]}""")
            assertNull(client.create(endpoint, model, prompt, emptyList(), file))
            file.checkBytes()
            val generate = server.request()
            assertEquals("/v1/images/generations", generate.path)
            assertEquals("Bearer fixture-only", generate.getHeader("Authorization"))
            val body = Json.parseToJsonElement(generate.body.readUtf8()).jsonObject
            assertEquals(prompt, body.getValue("prompt").jsonPrimitive.content)
            assertFalse("response_format" in body)
            server.reply("""{"data":[{"b64_json":"AQID"}]}""")
            client.create(endpoint, model, prompt, listOf(reference()), file)
            val edit = server.request()
            assertEquals("/v1/images/edits", edit.path)
            assertTrue(edit.getHeader("Content-Type").orEmpty().startsWith("multipart/form-data"))
            assertTrue(edit.body.readUtf8().contains("name=\"image[]\"; filename=\"ref-0.png\""))
            file.checkBytes()
        }
    }

    @Test fun geminiPartSkipsThoughtImageAndUsesKeyHeader() = runBlocking {
        MockWebServer().use { server ->
            val endpoint = server.endpoint("gemini")
            server.reply("""{"models":[{"name":"models/gemini-2.5-flash-image","supportedGenerationMethods":["generateContent"]},{"name":"models/gemini-2.5-pro"}]}""")
            val model = client.models(endpoint).single()
            assertEquals("/v1/models?pageSize=1000", server.request().path)
            assertTrue(model.accepts(3)); assertFalse(model.accepts(4))
            val file = output()
            server.reply("""{"candidates":[{"content":{"parts":[{"thought":true,"inlineData":{"mimeType":"image/png","data":"AA=="}},
                {"text":"response"},{"inlineData":{"mimeType":"image/png","data":"AQID"}}]}}]}""")
            assertNull(client.create(endpoint, model, prompt, listOf(reference()), file))
            val request = server.request()
            assertEquals("/v1/models/gemini-2.5-flash-image:generateContent", request.path)
            assertNull(request.getHeader("Authorization"))
            assertEquals("fixture-only", request.getHeader("x-goog-api-key"))
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            val parts = body.getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray
            assertEquals(prompt, parts[0].jsonObject.getValue("text").jsonPrimitive.content)
            assertEquals("AQID", parts[1].jsonObject.getValue("inline_data").jsonObject.getValue("data").jsonPrimitive.content)
            assertTrue(body.getValue("generationConfig").toString().contains("IMAGE"))
            file.checkBytes()
        }
    }

    @Test fun openRouterDedicatedImageApiCostsAndReferences() = runBlocking {
        MockWebServer().use { server ->
            val endpoint = server.endpoint("openrouter")
            server.reply("""{"data":[{"id":"provider/art","input_modalities":[{"type":"image","supported_inputs":{"references":{"min":0,"max":2}}}]}]}""")
            val model = client.models(endpoint).single()
            assertTrue(model.accepts(2)); assertFalse(model.accepts(3))
            assertEquals("/v1/images/models", server.request().path)
            server.reply("""{"data":[{"b64_json":"AQID"}],"usage":{"cost":0.027}}""")
            val file = output()
            assertEquals(0.027, client.create(endpoint, model, prompt, listOf(reference()), file)!!, 0.0000001)
            val req = server.request()
            assertEquals("/v1/images", req.path)
            val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
            assertEquals("data:image/png;base64,AQID", body.getValue("input_references").jsonArray.single().jsonObject
                .getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content)
            file.checkBytes()
        }
    }

    @Test fun billablePostIsNeverReplayedOrFollowed() = runBlocking {
        MockWebServer().use { server ->
            val endpoint = server.endpoint("openai")
            val m = ImageModel("gpt-image-1")
            val file = output()
            server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", server.url("/stop")))
            server.reply("""{"data":[{"url":"https://example.invalid/image"}]}""")
            repeat(3) { i ->
                assertTrue(runCatching { client.create(endpoint, m, prompt, emptyList(), file) }.exceptionOrNull() is ProviderIssue)
                assertEquals(i + 1, server.requestCount)
            }
            assertTrue(runCatching { client.create(endpoint, m, prompt, listOf(reference()), file) }.isFailure)
            assertEquals(3, server.requestCount)
        }
    }
}
