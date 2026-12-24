package dev.kento.data.net

import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.Settings
import dev.kento.llm.Compatibility
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ProbeBoundariesTest {
    private val local = Settings(id = "local-test", provider = "ollama", baseUrl = "http://127.0.0.1:11434",
        model = "tiny", catalog = listOf(ModelOption("tiny", vision = true, tools = false, priceIn = 0.0, priceOut = 0.0)))
    @After fun cleanup() = RequestHistory.resetAll()

    @Test fun syntheticLocalVisionIsCheckedAgainstRandomDigits() = runBlocking {
        var number = ""
        var images = 0
        val result = Probe.run(local, image = { digits ->
            number = digits
            "data:image/png;base64,AA=="
        }) { _, turns, _, _, _, _ ->
            val response = if (turns.last().images.isNotEmpty()) {
                images++
                number
            } else "KENTO"
            flowOf(Delta(response), Delta("", usage = Reported(20, 4, 1, 0)))
        }
        assertTrue(number.matches(Regex("[1-9][0-9]{3}")))
        assertEquals(1, images)
        assertTrue(result, "Зрение: ✓" in result || "Vision: ✓" in result)
    }

    @Test fun onceTheReportedUsageConsumesTheBudgetNoMoreTestsAreStarted() = runBlocking {
        var calls = 0
        Probe.run(local, image = { error("Late image") }) { _, _, _, _, _, _ ->
            calls++
            flowOf(Delta("KENTO"), Delta("", usage = Reported(3980, 40, 0, 0)))
        }
        assertEquals(1, calls)
    }

    @Test fun manualOverridesCannotRemoveTheProbeCap() {
        val api = Provider()
        val s = local.copy(provider = "custom", apiKey = "fake")
        assertEquals(0.0, api.probeEstimate(s)!!, 1e-10)
        for (profile in listOf(Compatibility(rename = mapOf("max_tokens" to "wrong")),
            Compatibility(omit = setOf("max_completion_tokens")), Compatibility(outputField = "custom"))) {
            assertNull(api.probeEstimate(s.copy(compatibility = profile)))
        }
    }

    @Test fun noPartialCredentialAtJournalCutoffEvenAcrossDeltas() {
        val s = local.copy(apiKey = "a-fixture-credential")
        val capture = RequestCapture(s)
        capture.append(".".repeat(11_990))
        capture.response(Delta("a-fixture-"))
        capture.response(Delta("credential"))
        assertFalse("a-fixture" in capture.toString())
        assertTrue(capture.toString().length <= 12_000)
        val request = RequestCapture(s)
        request.request(".".repeat(5_990) + s.apiKey)
        assertFalse("a-fixture" in request.toString())
    }
}
