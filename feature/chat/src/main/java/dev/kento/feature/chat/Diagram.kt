package dev.kento.feature.chat

import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Previews and other standalone Markdown do not have a chat page to own their WebView. */
@Composable
private fun rememberStandaloneRenderer(): DiagramRenderer {
    val renderer = remember { DiagramRenderer() }
    DisposableEffect(renderer) { onDispose { renderer.close() } }
    return renderer
}

@Composable
internal fun DiagramBlock(code: String) = key(code) {
    val context = LocalContext.current.applicationContext
    val owner = LocalChatRenderCache.current
    val cache = owner?.diagrams
    val renderer = owner?.renderer ?: rememberStandaloneRenderer()
    val result by produceState(cache?.get(code), renderer) {
        if (value == null) value = renderer.render(context, code, cache)
    }
    var expanded by remember { mutableStateOf(false) }
    val diagram = result?.bitmap
    when {
        result == null -> Box(Modifier.fillMaxWidth().height(152.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.dp)
        }
        diagram == null -> Column(Modifier.fillMaxWidth()) {
            PlainCodeBlock("mermaid", code)
            Text(tr("Ошибка диаграммы: {0}", result?.error.orEmpty()), color = Warning, modifier = Modifier.padding(top = 6.dp))
        }
        else -> {
            Image(diagram.asImageBitmap(), contentDescription = tr("Открыть диаграмму"),
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).clip(RoundedCornerShape(16.dp))
                    .clickable { expanded = true }, contentScale = ContentScale.Fit)
            if (expanded) FullDiagram(diagram, code) { expanded = false }
        }
    }
}

@Composable
private fun FullDiagram(bitmap: Bitmap, code: String, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf(false) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        if (uri != null) scope.launch(Dispatchers.Main.immediate) {
            val message = try {
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                }
                tr("Файл сохранён")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { tr("Не удалось сохранить файл") }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Night).systemBarsPadding()) {
            ScreenBar(tr("Диаграмма"), close)
            if (source) {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(12.dp)) {
                    PlainCodeBlock("mermaid", code)
                }
            } else {
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
                    val widthPx = constraints.maxWidth
                    val heightPx = constraints.maxHeight
                    val transform = rememberTransformableState { change, delta, _ ->
                        zoom = (zoom * change).coerceIn(1f, 8f)
                        val x = (zoom - 1f) * widthPx / 2f
                        val y = (zoom - 1f) * heightPx / 2f
                        pan = Offset((pan.x + delta.x).coerceIn(-x, x), (pan.y + delta.y).coerceIn(-y, y))
                    }
                    Image(bitmap.asImageBitmap(), contentDescription = tr("Диаграмма"),
                        modifier = Modifier.fillMaxSize().transformable(transform).graphicsLayer {
                            scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y
                        }, contentScale = ContentScale.Fit)
                }
            }
            Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton({ source = !source }) { Text(if (source) tr("Показать диаграмму") else tr("Показать код")) }
                TextButton({
                    try { save.launch("Kento.png") }
                    catch (_: Exception) { Toast.makeText(context, tr("Не удалось сохранить файл"), Toast.LENGTH_SHORT).show() }
                }) { Text(tr("Сохранить PNG")) }
            }
        }
    }
}
