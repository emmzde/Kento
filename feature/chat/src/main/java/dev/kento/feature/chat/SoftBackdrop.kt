package dev.kento.feature.chat

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** Blur a quarter-size render layer. Keep the original full-resolution content for sharp frames. */
@Composable
internal fun Modifier.softBackdrop(radius: Dp, strength: () -> Float): Modifier {
    if (Build.VERSION.SDK_INT < 31) return this
    val layer = rememberGraphicsLayer()
    val density = LocalDensity.current
    val effects = remember(radius, density) {
        val max = with(density) { radius.roundToPx() }
        Array(max + 1) { px -> if (px == 0) null else BlurEffect(px / 4f, px / 4f) }
    }
    return drawWithContent {
        val effect = effects[(strength().coerceIn(0f, 1f) * effects.lastIndex).roundToInt()]
        if (effect == null) {
            drawContent()
        } else {
            val small = IntSize((size.width.toInt() + 3) / 4, (size.height.toInt() + 3) / 4)
            layer.renderEffect = effect
            layer.record(size = small) {
                scale(.25f, pivot = Offset.Zero) { this@drawWithContent.drawContent() }
            }
            scale(4f, pivot = Offset.Zero) { drawLayer(layer) }
        }
    }
}
