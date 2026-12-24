package dev.kento.data.db

import dev.kento.data.net.Usage
import dev.kento.data.settings.LongContext
import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.Settings
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class BranchSpendingTest {
    @Test fun selectingOneOfSeveralForksNeverJumpsToItsCousin() {
        val graph = Branches(listOf(BranchNode(1, null), BranchNode(2, 1), BranchNode(3, 2),
            BranchNode(4, 3), BranchNode(5, 1), BranchNode(6, 5), BranchNode(7, 6),
            BranchNode(8, 3), BranchNode(9, null), BranchNode(10, 9)))
        assertEquals(listOf(1L, 9L), graph.alternatives(1))
        assertEquals(listOf(2L, 5L), graph.alternatives(5))
        assertEquals(setOf(2L, 3L, 4L, 8L), graph.descendants(2))
        assertEquals(8L, graph.latestBelow(2))
        assertEquals(7L, graph.replacementFor(2))
        assertEquals(8L, graph.replacementFor(5))
        assertEquals(4L, graph.replacementFor(8))
        assertNull(graph.replacementFor(7))
        assertNull(graph.latestBelow(123))
        assertTrue(graph.alternatives(123).isEmpty())
    }

    @Test fun longSingleHistoryAndCorruptCyclesAreBounded() {
        val nodes = (1L..20_000L).map { BranchNode(it, (it - 1).takeIf { parent -> parent > 0 }) }
        val graph = Branches(nodes)
        assertEquals(20_000L, graph.latestBelow(1))
        assertTrue(graph.alternatives(20_000L).isEmpty())
        assertEquals(setOf(1L, 2L), Branches(listOf(BranchNode(1, 2), BranchNode(2, 1))).descendants(1))
    }

    @Test fun temporaryNeverSharesMemoryAndAnExplicitChoiceWins() {
        val c = Conversation("test", "", 0)
        assertFalse(c.memoryEnabled(false))
        assertTrue(c.memoryEnabled(false, "on"))
        assertFalse(c.memoryEnabled(true, "off"))
        assertTrue(c.copy(memoryMode = "on").memoryEnabled(false, "off"))
        assertFalse(c.copy(memoryMode = "off").memoryEnabled(true, "on"))
        assertFalse(c.copy(temporary = true, memoryMode = "on").memoryEnabled(true, "on"))
    }

    private fun at(value: String) = Instant.parse(value).toEpochMilli()

    private fun row(date: String, paid: Double = 0.0, estimated: Double = 0.0) =
        UsageEntry(at = at(date), connectionId = "mock", modelId = "example", kind = "chat",
            usage = Usage(charged = paid, estimated = estimated, requests = 1, exact = if (paid > 0) 1 else 0).encode(),
            priceSource = if (paid > 0) "provider" else "catalog")

    @Test fun aNewMonthStartsAtLocalMidnightAndIncludesTheBoundary() {
        val baku = ZoneId.of("Asia/Baku")
        val now = at("2026-11-30T20:00:02Z")
        val period = SpendingPeriod.of(now, baku)
        assertEquals(at("2026-11-30T20:00:00Z"), period.day)
        assertEquals(period.day, period.month)
        val ledger = listOf(row("2026-11-30T19:59:59Z", paid = 12.0),
            row("2026-11-30T20:00:00Z", paid = .5),
            row("2026-11-30T20:00:01Z", estimated = .3),
            row("2026-11-30T20:00:03Z", paid = 5.0))
        val status = SpendingLimits(1.0, 2.0).evaluate(ledger, now = now, zone = baku)
        assertEquals(.8, status.fraction, 1e-8)
        assertTrue(status.warn && status.daily && !status.blocked)
        val projected = SpendingLimits(1.0, 2.0).evaluate(ledger, estimate = .1, pending = .1, now = now, zone = baku)
        assertTrue(projected.blocked && projected.overrideAllowed)
        val strict = SpendingLimits(0.0, .75, true).evaluate(ledger, now = now, zone = baku)
        assertTrue(strict.blocked && !strict.overrideAllowed && !strict.daily)
    }

    @Test fun daylightSavingsAndMissingPrices() {
        val ny = ZoneId.of("America/New_York")
        val now = at("2026-03-09T03:30:00Z")
        val period = SpendingPeriod.of(now, ny)
        assertEquals(at("2026-03-08T05:00:00Z"), period.day)
        assertEquals(at("2026-03-01T05:00:00Z"), period.month)
        val rows = listOf(row("2026-03-07T19:00:00Z", paid = 4.0), row("2026-03-09T02:00:00Z", paid = .5))
        val status = SpendingLimits(dayUsd = 2.0, monthUsd = 5.0).evaluate(rows, now = now, zone = ny)
        assertEquals(.9, status.fraction, 1e-8)
        assertFalse(status.daily)
        assertFalse(SpendingLimits(strict = true).evaluate(emptyList(), null).blocked)
        assertTrue(SpendingLimits(dayUsd = 1.0).evaluate(emptyList(), null).warn)
        assertTrue(SpendingLimits(dayUsd = 1.0, strict = true).evaluate(emptyList(), null).blocked)
        assertFalse(SpendingLimits(dayUsd = 1.0, strict = true).evaluate(emptyList(), null).overrideAllowed)
    }

    @Test fun reserveAtFullOutputPriceAndRespectLongContextAndManualRates() {
        val plan = ModelOption(id = "large", priceIn = 2.0, priceOut = 4.0,
            longContext = LongContext(10_000L, 4.0, .1, 8.0))
        val s = Settings(model = plan.id, catalog = listOf(plan))
        assertEquals(.024, checkNotNull(projectedCost(s, 10_000, 1_000)), 1e-9)
        assertEquals(.052, checkNotNull(projectedCost(s, 11_000, 1_000)), 1e-9)
        val manual = s.copy(overrides = mapOf(plan.id to plan.copy(priceOut = 40.0)))
        assertEquals(.060, checkNotNull(projectedCost(manual, 10_000, 1_000)), 1e-9)
        assertNull(projectedCost(s.copy(model = "absent"), 1, 1))
        assertEquals(0.0, checkNotNull(projectedCost(s.copy(provider = "ollama"), 100, 100)), 0.0)
    }

    @Test fun reserveIncludesEveryFixedFeeAndWorstCaseCacheWrites() {
        val option = ModelOption("fixed", priceIn = 2.0, priceOut = 4.0, priceCacheWrite = 5.0, pricePerRequest = .03)
        fun estimate(model: ModelOption) = projectedCost(Settings(model = model.id, catalog = listOf(model)), 10_000, 1_000)
        assertEquals(.084, checkNotNull(estimate(option)), 1e-9)
        assertEquals(.030, checkNotNull(estimate(option.copy(priceIn = 0.0, priceOut = 0.0, priceCacheWrite = 0.0))), 1e-9)
        assertNull(estimate(option.copy(priceOut = null)))
        assertNull(estimate(option.copy(pricePerRequest = Double.NaN)))
        assertNull(estimate(option.copy(pricePerRequest = -1.0)))
    }
}
