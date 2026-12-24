package dev.kento.data.net

import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.Settings
import dev.kento.llm.Adapter
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class CapabilityContractTest {
    private val tools = Json.parseToJsonElement("""[{"type":"function","function":{"name":"save_facts"}}]""").jsonArray
    private val chat = listOf(Turn("user", "test"))

    @Test fun forcedChoiceAndToolsAreIndependentCapabilitiesForOneKnownModel() {
        val options = modelCatalog("""{"data":[{"id":"gemma-4-26b-storyteller"},{"id":"gemma-other"},
            {"id":"declared","supports_forced_tool_choice":false}]}""")
        val s = Settings(model = options.first().id, catalog = options)
        assertEquals(false, options.first().forcedToolChoice)
        assertFalse(s.supportsForcedChoice())
        assertTrue(s.supportsTools())
        assertTrue("tools" in payload(s, chat, tools, toolChoice = "save_facts"))
        assertFalse("tool_choice" in payload(s, chat, tools, toolChoice = "save_facts"))
        assertFalse("tool_choice" in payload(s.copy(catalog = emptyList()), chat, tools, toolChoice = "required"))
        assertEquals("none", payload(s, chat, tools, toolChoice = "none").str("tool_choice"))
        assertTrue("tool_choice" in payload(s.copy(model = "gemma-other"), chat, tools, toolChoice = "save_facts"))
        assertFalse("tool_choice" in payload(s.copy(model = "declared"), chat, tools, toolChoice = "save_facts"))
        assertTrue(s.copy(provider = "custom", catalog = listOf(ModelOption(s.model))).supportsForcedChoice())
    }

    @Test fun generic400OrARejectedParameterNeverTurnsOffTools() = runBlocking {
        MockWebServer().use { host ->
            val api = Provider(backoff = emptyList())
            val s = Settings(model = "unaffected", baseUrl = host.url("/v1").toString())
            suspend fun failure(message: String): ProviderIssue {
                host.enqueue(MockResponse().setResponseCode(400).setBody(message))
                return runCatching { api.stream(s, chat, tools).toList() }.exceptionOrNull() as ProviderIssue
            }
            assertNotEquals("unsupported_tools", failure("""{"error":{"message":"Bad request"}}""").code)
            assertNotEquals("unsupported_tools", failure(
                """{"error":{"param":"temperature","message":"unsupported temperature with tools"}}""").code)
            assertNotEquals("unsupported_tools", failure(
                """{"error":{"message":"unsupported tool_choice; tools are available"}}""").code)
            assertEquals("unsupported_tools", failure("""{"error":{"message":"This model does not support tools"}}""").code)
            assertEquals(4, host.requestCount)
            repeat(4) { assertTrue("tools" in host.takeRequest().body.readUtf8()) }
        }
    }

    @Test fun declaredOutputModalitiesAndUnambiguousIdsFilterNonChatModelsOnly() {
        val raw = Json.parseToJsonElement("""{"data":[
            {"id":"a","architecture":{"output_modalities":["audio"]}},
            {"id":"b","output_modalities":["text"],"input_modalities":["image"]},
            {"id":"c","output_modalities":["image"]},
            {"id":"text-embedding-3-small"},{"id":"vendor/rerank-v3"},{"id":"unknown"},
            {"id":"gpt-4o-mini-tts"},{"id":"whisper-large-v3"}]}""")
        val models = Adapter("custom").models(raw).map { it.option("custom") }
        assertEquals(listOf("voice","chat","image","embedding","rerank","","voice","voice"), models.map { it.kind })
        assertEquals(listOf("b","unknown"), models.filter { it.chatEligible() }.map { it.id })
    }
}
