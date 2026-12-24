package dev.kento.data.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class LocalToolsTest {
    @Test fun usesDecimalPrecedenceAssociativityAndPercentages() {
        val cases = mapOf(
            "0.1 + .2" to "0.3", "1e-2 + 7.99" to "8", "(.25 + 0.75) × 5 ÷ 2" to "2.5",
            "2^3^2" to "512", "2^-3" to "0.125", "-2^2" to "-4", "(-2)^2" to "4",
            "15%" to "0.15", " 200 + 10% " to "220", "500-20%+10%" to "440",
            "200*5%" to "10", "100+2*3%" to "100.06", "sqrt(144)" to "12",
            "round(sqrt(2), 6)" to "1.414214", "round(-2.505, 2)" to "-2.51",
            "max(abs(-2), min(5,3))" to "3", "sqrt(0)" to "0"
        )
        cases.forEach { (input, expected) -> assertEquals(input, expected, Calculator.calculate(input)) }
    }

    @Test fun rejectsBrokenOutOfBoundsOrExecutableExpressions() {
        listOf("", "1/0", "0^0", "(1 + 2", "1 2", "1.5e", "1=1", "1^0.5", "2^1001", "1e-900^8",
            "-".repeat(70) + "1", "(".repeat(60) + "1" + ")".repeat(60), "1".repeat(1025), "sqrt(-1)",
            "round(1,500)", "abs(1,2)", "1;print('x')", "other(5)").forEach {
            assertTrue(it, runCatching { Calculator.calculate(it) }.isFailure)
        }
    }

    @Test fun dimensionsAreNotInterchangeable() {
        assertEquals("1.609344", convert("1", "mi", "km"))
        assertEquals("1024", convert("1", "MiB", "KiB"))
        assertEquals("1000", convert("1", "MB", "KB"))
        assertEquals("10", convert("36", "km/h", "m/s"))
        assertEquals("32", convert("0", "C", "F"))
        assertEquals("0", convert("-459.67", "F", "K"))
        assertTrue(runCatching { convert("-1", "K", "F") }.isFailure)
        assertTrue(runCatching { convert("1000", "g", "km") }.isFailure)
        assertTrue(runCatching { convert("1E900000", "g", "kg") }.isFailure)
    }

    @Test fun readsFixedClockAcrossMidnightAndMeasuresSignedCalendarDays() = runBlocking {
        val clock = Clock.fixed(Instant.parse("2024-02-29T23:30:00Z"), ZoneOffset.UTC)
        val date = localTools(clock).single { it.name == "date_time" }
        suspend fun result(input: String): String {
            val output = date.run(Json.parseToJsonElement(input).jsonObject)
            return Json.parseToJsonElement(output.text).jsonObject.getValue("result").jsonPrimitive.content
        }
        assertTrue(result("""{"zone":"Asia/Baku"}""").startsWith("2024-03-01T03:30+04:00"))
        assertEquals("2", result("""{"start":"2024-02-28","end":"2024-03-01"}"""))
        assertEquals("-1", result("""{"start":"2023-03-01","end":"2023-02-28"}"""))
        assertTrue(runCatching { result("""{"zone":"Unavailable/Nowhere"}""") }.exceptionOrNull() is ToolRefusal)
        assertTrue(runCatching { result("""{"start":"2023-02-29","end":"2023-03-01"}""") }.exceptionOrNull() is ToolRefusal)
    }
}
