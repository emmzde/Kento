package dev.kento.feature.chat

import android.os.SystemClock
import dev.kento.data.db.SpendingStatus
import dev.kento.data.db.Message
import dev.kento.data.net.Usage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

// Reserve a little of the 1.2 s budget for a late UI frame and the switch to the final renderer.
private const val FINISH_DRAIN_MS = 1_100L

/** Keep the natural live pace. Once complete, also meet a time-based floor measured from the
 * original backlog, not the shrinking remainder or an assumed display refresh rate. */
internal fun nextVisibleCount(
    visible: Int, length: Int, live: Boolean, from: Int = visible, elapsedMs: Long = 0L
): Int {
    if (visible >= length) return length
    val backlog = length - visible
    val paced = visible + (backlog / 24).coerceIn(if (backlog > 2_000) 40 else 1, 80)
    if (live) return paced
    val start = from.coerceIn(0, visible)
    val elapsed = elapsedMs.coerceIn(0L, FINISH_DRAIN_MS)
    val due = start + ((length - start) * elapsed / FINISH_DRAIN_MS).toInt()
    return maxOf(paced, due)
}

/** Monotonic time only: changing device time or zone cannot turn a slow answer into a negative duration. */
internal class ReplyTimer(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private val start = now()
    var ttftMs: Long = 0
        private set
    fun visible() { if (ttftMs == 0L) ttftMs = elapsed().coerceAtLeast(1L) }
    fun elapsed(): Long = (now() - start).coerceAtLeast(0L)
}

internal data class ReplySpeed(val perSecond: Double, val native: Boolean)

internal fun Message.replySpeed(measured: Usage): ReplySpeed? = when {
    measured.evalDurationNs > 0 && measured.evalCount > 0 ->
        ReplySpeed(measured.evalCount * 1e9 / measured.evalDurationNs, native = true)
    genMs > ttftMs && ttftMs > 0 && measured.output > 0 ->
        ReplySpeed(measured.output * 1000.0 / (genMs - ttftMs), native = false)
    else -> null
}

/** Serializes budget prompts even when three comparisons hit the cap together. Each prompt is one-use. */
internal class BudgetGate {
    class Question(val status: SpendingStatus, val answer: CompletableDeferred<Boolean>)
    val pending = MutableStateFlow<Question?>(null)
    private val mutex = Mutex()

    suspend fun authorize(status: SpendingStatus): Boolean = mutex.withLock {
        if (!status.overrideAllowed) return@withLock false
        val question = Question(status, CompletableDeferred())
        pending.value = question
        try { withTimeoutOrNull(120_000L) { question.answer.await() } == true }
        finally {
            pending.value = null
            question.answer.cancel()
        }
    }
}
