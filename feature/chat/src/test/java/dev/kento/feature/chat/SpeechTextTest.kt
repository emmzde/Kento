package dev.kento.feature.chat

import org.junit.Assert.*
import org.junit.Test

class SpeechTextTest {
    @Test fun speaksLabelsAndProseOnly() {
        val source = "# **Hello** [world](https://example.com)!\n\n" +
            "1. Энергия \\(E=mc^2\\) и `\$x\$` есть.\n2. Цена от $5 до $10.\n\n" +
            "```kotlin\nval dangerous = 1\n```\n\n![alt](file://url) <https://example.com>"
        assertEquals("Hello world! Энергия и есть. Цена от $5 до $10.", SpeechText.prepare(source))
    }

    @Test fun ignoresFencesAndDisplayMathButKeepsTables() {
        val source = "| Name | Value |\n|---|---|\n| A | 42 |\n\n\$\$x^2=4\$\$\n\n~~~html\n<a>hidden"
        assertEquals("Name Value A 42", SpeechText.prepare(source))
        assertEquals("", SpeechText.prepare("`skip`\n\n\\[ skip \\]"))
    }

    @Test fun splitsLongInputWithoutLosingContentOrBreakingEmoji() {
        val text = "Example sentence. " + "🌏".repeat(4000) + " End."
        val parts = SpeechText.parts(text, 21).toList()
        assertEquals("Example sentence.", parts.first())
        assertTrue(parts.all { it.length <= 21 && !it.first().isLowSurrogate() && !it.last().isHighSurrogate() })
        assertEquals(text.replace(" ", ""), parts.joinToString("").replace(" ", ""))
    }
}
