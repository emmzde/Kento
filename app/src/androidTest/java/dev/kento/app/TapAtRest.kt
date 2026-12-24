package dev.kento.app

import android.os.SystemClock
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performClick

/** The composer rides up with the keyboard, and Compose does not wait for that: tap once the target has stopped moving. */
internal fun SemanticsNodeInteraction.tapAtRest() {
    var place = fetchSemanticsNode().boundsInWindow
    var since = SystemClock.elapsedRealtime()
    val deadline = since + 5_000
    while (SystemClock.elapsedRealtime().let { it - since < 400 && it < deadline }) {
        Thread.sleep(40)
        val now = fetchSemanticsNode().boundsInWindow
        if (now != place) { place = now; since = SystemClock.elapsedRealtime() }
    }
    performClick()
}
