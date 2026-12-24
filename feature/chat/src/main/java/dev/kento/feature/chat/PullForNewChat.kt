package dev.kento.feature.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kento.core.text.tr
import dev.kento.core.ui.ActionBlue
import dev.kento.core.ui.Muted
import dev.kento.core.ui.Raised

/** Only a deliberate drag beyond the latest reply can start a chat. Never consume a fling or a draft. */
@Composable
internal fun PullForNewChat(enabled: Boolean, newChat: () -> Unit, content: @Composable () -> Unit) {
    val distance = with(LocalDensity.current) { 120.dp.toPx() }
    val haptics = LocalHapticFeedback.current
    val open by rememberUpdatedState(newChat)
    var pull by remember(enabled) { mutableFloatStateOf(0f) }
    val connection = remember(enabled, distance) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (pull == 0f || available.y <= 0f) return Offset.Zero
                val used = minOf(available.y, pull)
                pull -= used
                return Offset(0f, used)
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (!enabled || source != NestedScrollSource.UserInput || available.y >= 0f) return Offset.Zero
                val next = (pull - available.y).coerceAtMost(distance * 1.25f)
                if (pull < distance && next >= distance) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                pull = next
                return Offset(0f, available.y)
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (pull > 0f) {
                    if (enabled && pull >= distance) open()
                    pull = 0f
                    return Velocity(0f, available.y)
                }
                return Velocity.Zero
            }
        }
    }
    val amount by animateFloatAsState(pull / distance, if (pull > 0f) snap() else spring(stiffness = 520f), label = "newChat")
    // Clip the stationary viewport, not the moving list. At full pull the list moves by 105 dp,
    // farther than the toolbar's height, and the hint enters from below the composer.
    Box(Modifier.fillMaxSize().clipToBounds().nestedScroll(connection)) {
        Box(Modifier.fillMaxSize().graphicsLayer { translationY = -amount * 84.dp.toPx() }) { content() }
        if (amount > .01f) Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
            .graphicsLayer { alpha = amount.coerceIn(0f, 1f); translationY = (1f - amount) * 60.dp.toPx() },
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CircularProgressIndicator(progress = { amount.coerceIn(0f, 1f) }, modifier = Modifier.size(32.dp),
                color = ActionBlue, trackColor = Raised, strokeWidth = 2.dp)
            Text(tr("Новый чат"), color = Muted, fontSize = 13.sp)
        }
    }
}
