package dev.kento.feature.chat

import dev.kento.data.db.Message
import dev.kento.data.db.SpendingStatus
import dev.kento.data.net.Usage
import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.Settings
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ReplyMetricsTest {
    @Test fun livePaceStaysUnchangedButFinalBacklogsDrainEvenWithLateFrames() {
        for (length in listOf(4_096, 32_768)) {
            val from = 391
            assertEquals(from + 80, nextVisibleCount(from, length, true, from, 8_000))
            for (cadence in listOf(8L, 16L, 33L, 91L)) {
                var shown = from
                var elapsed = 0L
                while (shown < length && elapsed < 1_200) {
                    elapsed += cadence
                    val next = nextVisibleCount(shown, length, false, from, elapsed)
                    assertTrue(next in (shown + 1)..length)
                    if (elapsed < 500L) assertTrue(next < length)
                    shown = next
                }
                assertEquals(length, shown)
                assertTrue(elapsed <= 1_200L)
            }
            // Even the first frame can be delayed: do not start another animation at that point.
            assertEquals(from + (length - from) / 2, nextVisibleCount(from, length, false, from, 550))
            assertEquals(length, nextVisibleCount(from, length, false, from, 1_800))
        }
        assertEquals(1, nextVisibleCount(0, 8, true))
        assertEquals(4, nextVisibleCount(10, 4, true))
        assertEquals(4, nextVisibleCount(10, 4, false, 10, 20))
        assertEquals(Int.MAX_VALUE, nextVisibleCount(0, Int.MAX_VALUE, false, 0, Long.MAX_VALUE))
    }

    @Test fun thoughtTokensUpdateInPlaceAndOnlyARealNewLineChangesTheAnimationKey() {
        val prefix = "Earlier thought with emoji 🧩\n".repeat(2_000)
        val first = latestThought(prefix + "   New")
        val longer = latestThought(prefix + "   New thought 🧭  \r\n \n")
        assertEquals(prefix.length, first.offset)
        assertEquals(first.offset, longer.offset)
        assertEquals("New thought 🧭", longer.text)
        val next = latestThought(prefix + "   New thought 🧭\r\n  New thought 🧭")
        assertNotEquals(longer.offset, next.offset)
        assertEquals(longer.text, next.text)
        assertEquals(ThoughtLine(0, ""), latestThought("  \t\r\n"))
        assertEquals(ThoughtLine(0, "abc"), latestThought(" abc  "))
    }

    @Test fun pickerUsesManualCatalogOverridesAndOnlyShowsUsableChatModels() {
        val catalog = listOf(
            ModelOption("disabled", available = false),
            ModelOption("embedding", kind = "embedding"),
            ModelOption("picture", kind = "image"),
            ModelOption("voice", kind = "audio"),
            ModelOption("unknown"),
            ModelOption("override", kind = "image"),
            ModelOption("default", kind = "chat"),
            ModelOption("changed", kind = "chat")
        )
        val settings = Settings(model = "default", memoryModel = "", catalog = catalog, overrides = mapOf(
            "override" to ModelOption("override", kind = "chat", name = "Manual"),
            "changed" to ModelOption("changed", kind = "image")
        ))
        val options = settings.chatOptions()
        assertEquals(listOf("unknown", "default", "override"), options.map { it.id })
        assertEquals("Manual", options.last().name)
    }

    @Test fun firstVisibleEventAndFinalDurationUseOneMonotonicClock() = runBlocking {
        var clock = 20_000L
        val timer = ReplyTimer { clock }
        flowOf(20L to "", 80L to "hello", 160L to " there", 80L to "").collect { (delay, delta) ->
            clock += delay
            if (delta.isNotEmpty()) timer.visible()
        }
        assertEquals(100L, timer.ttftMs)
        assertEquals(340L, timer.elapsed())
        val hidden = ReplyTimer { clock }
        clock += 5
        assertEquals(0L, hidden.ttftMs)
        assertEquals(5L, hidden.elapsed())
    }

    @Test fun speedExcludesStartupAndOllamaEvaluationWinsOnlyWhenComplete() {
        val row = Message(chatId = "c", role = "assistant", ttftMs = 300, genMs = 2_300)
        val text = Usage(output = 90)
        assertEquals(ReplySpeed(45.0, native = false), row.replySpeed(text))
        assertEquals(ReplySpeed(45.0, native = false), row.replySpeed(text.copy(evalDurationNs = 1)))
        assertEquals(ReplySpeed(15.0, native = true), row.replySpeed(text.copy(evalCount = 30, evalDurationNs = 2_000_000_000)))
        assertNull(row.copy(ttftMs = 0).replySpeed(text))
        assertNull(row.copy(genMs = 300).replySpeed(text))
        assertNull(row.replySpeed(Usage()))
    }

    @Test fun knownPromptBeatsTheEstimateAndUnknownWindowsHaveNoPercentage() {
        val row = Message(chatId = "c", role = "assistant", promptTokens = 8_000, promptEstimate = 1_000, contextWindow = 10_000)
        assertEquals(80, row.occupancy())
        assertEquals(10, row.copy(promptTokens = 0).occupancy())
        assertEquals(100, row.copy(promptTokens = Int.MAX_VALUE).occupancy())
        assertNull(row.copy(contextWindow = 0).occupancy())
        assertNull(row.copy(promptTokens = 0, promptEstimate = 0).occupancy())
    }

    @Test fun approvingOneParallelRequestDoesNotApproveTheNext() = runBlocking {
        withTimeout(5_000L) {
            val gate = BudgetGate()
            val capped = SpendingStatus(1.0, daily = true, unknown = false, strict = false)
            assertFalse(gate.authorize(capped.copy(strict = true)))
            assertNull(gate.pending.value)
            val a = async { gate.authorize(capped) }
            val first = gate.pending.filterNotNull().first()
            val b = async { gate.authorize(capped) }
            first.answer.complete(true)
            val second = gate.pending.filterNotNull().first { it !== first }
            assertTrue(a.await())
            second.answer.complete(false)
            assertFalse(b.await())
            assertNull(gate.pending.value)
        }
    }
}
