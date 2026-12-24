package dev.kento.data.net

import dev.kento.data.settings.Settings
import dev.kento.llm.Adapter
import dev.kento.llm.LlmRequest
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ReplayParityTest {
    @Test fun replayTheSameSixArchivedStreamsThroughNativeAndUnknownDialects() {
        fun decode(recording: String, provider: String): List<Delta> {
            val bytes = requireNotNull(javaClass.getResource("/refuseless/$recording.sse")).readBytes()
            return buildList {
                Adapter(provider).stream(LlmRequest("sample", emptyList()), Buffer().write(bytes)) { event ->
                    val delta = event.delta() ?: return@stream
                    // A compatible dialect also learns opaque replay; compare only public event data.
                    if (delta.replay.isEmpty()) add(delta.copy(tool = delta.tool?.copy(native = null)))
                }
            }
        }
        for (name in listOf("plain", "reasoning-deepseek", "reasoning-glm", "reasoning-kimi", "tools-deepseek", "tools-glm")) {
            val strict = decode(name, "refuseless")
            val compatible = decode(name, "custom")
            assertEquals(name, strict.filter { it.thinking }.joinToString("") { it.text },
                compatible.filter { it.thinking }.joinToString("") { it.text })
            assertEquals(name, strict.filterNot { it.thinking }.joinToString("") { it.text },
                compatible.filterNot { it.thinking }.joinToString("") { it.text })
            assertEquals(name, strict.mapNotNull { it.tool }, compatible.mapNotNull { it.tool })
            assertEquals(name, strict.mapNotNull { it.usage }, compatible.mapNotNull { it.usage })
        }
    }

    @Test fun partialFailureStillPreservesAlreadyReportedUsage() {
        val meter = UsageMeter()
        runBlocking(meter) {
            MockWebServer().use { host ->
                val s = Settings(id = "partial-test", provider = "custom", model = "demo", baseUrl = host.url("/v1").toString())
                host.enqueue(MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"half\"}}]," +
                    "\"usage\":{\"prompt_tokens\":14,\"completion_tokens\":3}}\n\n"))
                val call = runCatching { Provider(backoff = listOf(0)).stream(s, listOf(Turn("user","hello"))).toList() }
                assertTrue(call.exceptionOrNull() is StreamCut)
                assertEquals(1, host.requestCount)
                assertEquals(14L, meter.value.input)
                assertEquals(3L, meter.value.output)
                assertEquals(0, meter.value.guessed)
                RequestHistory.forget(s.id)
            }
        }
    }
}
