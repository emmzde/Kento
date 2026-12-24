package dev.kento.data.db

import dev.kento.data.net.Usage
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class SpendingSummaryTest {
    private val zone = ZoneId.of("Asia/Baku")
    private val now = Instant.parse("2026-05-15T20:02:00Z").toEpochMilli()
    private val period = SpendingPeriod.of(now, zone)
    private val limits = SpendingLimits(dayUsd = 1.0, monthUsd = 2.0)
    private fun row(at: Long, connection: String, model: String, chat: String, kind: String, usage: Usage) =
        UsageEntry(at = at, connectionId = connection, modelId = model, chatId = chat, kind = kind,
            usage = usage.encode(), priceSource = if (usage.precise) "provider" else "catalog")
    private val exact = Usage(input = 800, output = 30, cached = 300, reasoning = 8, charged = .5, exact = 1, requests = 1)
    private val quote = Usage(input = 230, output = 21, cacheWrite = 20, estimated = .375, requests = 1, guessed = 1)
    private val unknown = Usage(input = 5, output = 1, requests = 1, unpriced = 1)
    private val rows = listOf(
        row(period.month - 1, "old", "legacy", "archive", "chat", exact),
        row(period.month, "green", "light", "alpha", "title", exact),
        row(period.day - 1, "green", "light", "alpha", "title", quote),
        row(period.day, "blue", "shared", "beta", "chat", exact),
        row(now - 1, "green", "shared", "", "tool", quote),
        row(now, "blue", "light", "beta", "chat", unknown),
        row(now + 1, "future", "ignored", "", "chat", exact)
    )
    private fun slice(group: String, range: String = "day") = summarizeSpending(rows, limits, now, range, group, zone)

    /** Every kind the app writes has a name; the page once waited for "speech" and "memory" and showed raw "stt" and "facts". */
    @Test fun everyLedgerKindIsNamed() {
        val written = listOf("chat", "tool", "background", "probe", "title", "summary", "facts", "image", "search", "stt", "tts", "voice")
        for (kind in written) assertFalse(kind, spendingKind(kind).isNullOrBlank())
        assertEquals(written.size, written.map(::spendingKind).distinct().size)
        assertNull(spendingKind("from-a-newer-version"))
    }

    @Test fun reportGroupsSharedModelsAndIndependentAccountsChatsAndKinds() {
        assertEquals(mapOf("blue" to exact + unknown, "green" to quote), slice("connection").groups.toMap())
        assertEquals(mapOf("shared" to exact + quote, "light" to unknown), slice("model").groups.toMap())
        assertEquals(mapOf("beta" to exact + unknown, "" to quote), slice("chat").groups.toMap())
        assertEquals(mapOf("chat" to exact + unknown, "tool" to quote), slice("kind").groups.toMap())
        assertEquals(listOf("shared", "light"), slice("model").groups.map { it.first })
        assertEquals(emptyList<Pair<String, Usage>>(), summarizeSpending(emptyList(), limits, now, "day", "model", zone).groups)
    }

    @Test fun localDayMonthAndAllTimeDoNotResetTheGlobalBudget() {
        val today = exact + quote + unknown
        assertEquals(today, slice("kind").total)
        assertEquals(today + exact + quote, slice("kind", "month").total)
        assertEquals(today + exact + quote + exact, slice("kind", "all").total)
        assertEquals(slice("kind").status, slice("model", "all").status)
        assertTrue(checkNotNull(slice("kind").status).warn)
        assertFalse(checkNotNull(slice("kind").status).blocked)
    }

    @Test fun exactGuessedAndUnpricedStayDistinctWithTokensCacheAndReasoning() {
        val total = slice("chat").total
        assertEquals(1_035L, total.input)
        assertEquals(52L, total.output)
        assertEquals(300L, total.cached)
        assertEquals(20L, total.cacheWrite)
        assertEquals(8L, total.reasoning)
        assertEquals(3, total.requests)
        assertEquals(1, total.guessed)
        assertEquals(1, total.exact)
        assertEquals(1, total.unpriced)
        assertEquals(.5, total.charged, 0.0)
        assertEquals(.375, total.estimated, 0.0)
        assertEquals(.875, total.cost, 0.0)
        assertFalse(total.precise)
        assertTrue(exact.precise)
    }
}
