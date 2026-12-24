package dev.kento.data.log

import org.junit.Assert.*
import org.junit.Test

class JournalTest {
    /** A failed class initializer names only itself at the top; the reason sits far below, after the whole call stack. */
    @Test fun shortTraceKeepsTheRootCause() {
        fun deep(n: Int): Nothing = if (n > 0) deep(n - 1) else throw ExceptionInInitializerError(IllegalArgumentException("bad pattern"))
        val trace = Journal.shortTrace(assertThrows(ExceptionInInitializerError::class.java) { deep(60) })
        assertTrue(trace, trace.startsWith("java.lang.ExceptionInInitializerError"))
        assertTrue(trace, trace.contains("Caused by: java.lang.IllegalArgumentException: bad pattern"))
        assertTrue(trace, trace.lines().size <= 24 + 3 * 5)
    }

    @Test fun shortTraceDoesNotRepeatACauseItAlreadyShows() {
        val error = IllegalStateException("outer", IllegalArgumentException("inner")).apply {
            stackTrace = stackTrace.take(2).toTypedArray()
            cause!!.stackTrace = stackTrace
        }
        assertEquals(1, Regex("Caused by:").findAll(Journal.shortTrace(error)).count())
    }
}
