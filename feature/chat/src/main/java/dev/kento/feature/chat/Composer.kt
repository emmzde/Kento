package dev.kento.feature.chat

import dev.kento.core.text.tr

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.delay
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.kento.core.ui.*
import dev.kento.data.media.seesImages
import dev.kento.data.settings.Settings

// Padding is read during measurement. The field, attachments and controls don't need
// recomposition on each frame while the keyboard moves.
private class ComposerInsets(
    private val start: () -> Dp,
    private val end: () -> Dp,
    private val bottom: () -> Dp,
    private val top: () -> Dp = { 0.dp }
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection) =
        if (layoutDirection == LayoutDirection.Ltr) start() else end()
    override fun calculateRightPadding(layoutDirection: LayoutDirection) =
        if (layoutDirection == LayoutDirection.Ltr) end() else start()
    override fun calculateTopPadding() = top()
    override fun calculateBottomPadding() = bottom()
}

/**
 * One pill that keeps the text field in place and slides the controls around it:
 * idle it is a single row, while typing it grows a second row with the model name and actions.
 */
@Composable
internal fun Composer(vm: ChatViewModel, settings: Settings?, sending: Boolean, ready: Boolean,
    focus: FocusRequester, startVoice: () -> Unit, onFocus: (Boolean) -> Unit, choose: () -> Unit, send: () -> Unit) {
    val text by vm.input.collectAsStateWithLifecycle()
    val imageMode by vm.imageMode.collectAsStateWithLifecycle()
    val imageApi by vm.images.collectAsStateWithLifecycle()
    val all by vm.attachments.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val chat by vm.activeId.collectAsStateWithLifecycle()
    val editing by vm.editing.collectAsStateWithLifecycle()
    val draft = remember(all, chat) { all.filter { it.chatId == chat && it.messageId == null } }
    val voice = vm.voice
    var focused by remember { mutableStateOf(false) }
    val recording = voice.listening || voice.finishing
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val manager = LocalFocusManager.current
    LaunchedEffect(ime, density) {
        var visible = false
        snapshotFlow { ime.getBottom(density) > 0 }.collect { shown ->
            if (visible && !shown && focused && !voice.listening && !voice.finishing) manager.clearFocus()
            visible = shown
        }
    }
    val expanded = !recording && (imageMode || focused || draft.isNotEmpty() || text.isNotEmpty() || editing != 0L)
    val showSend = sending || text.isNotBlank() || draft.isNotEmpty()
    val locked = sending || importing
    val edge by animateDpAsState(if (expanded || recording) 12.dp else 19.dp, tween(220, easing = EaseOutCubic), label = "edge")
    val expansion by animateFloatAsState(if (expanded) 1f else 0f, tween(220, easing = EaseOutCubic), label = "expand")
    val end by animateDpAsState(if (expanded) 16.dp else if (sending) 92.dp else 48.dp,
        tween(220, easing = EaseOutCubic), label = "fieldEnd")
    val outside = remember { ComposerInsets(start = { edge }, end = { edge }, bottom = { 10.dp }) }
    val inside = remember {
        ComposerInsets(start = { 48.dp - 32.dp * expansion }, end = { end },
            top = { 12.dp + 3.dp * expansion }, bottom = { 12.dp + 39.dp * expansion })
    }
    val shape = RoundedCornerShape(24.dp)
    Column(Modifier.fillMaxWidth().padding(outside)
        .surface(shape, SurfaceHigh, outline = true)
        .pointerInput(focus, recording) {
            if (!recording) detectTapGestures { runCatching { focus.requestFocus() } }
        }) {
        AnimatedVisibility(!recording && (draft.isNotEmpty() || importing), enter = fadeIn(tween(220)) + expandVertically(spring(dampingRatio = 1f, stiffness = 520f)),
            exit = fadeOut(tween(120)) + shrinkVertically(spring(dampingRatio = 1f, stiffness = 520f))) {
            Column {
                DraftTiles(vm.media, draft, importing,
                    remove = if (locked) null else { row -> vm.changeMedia { vm.media.remove(row) } },
                    edit = if (locked) null else { row, edit -> vm.changeMedia { vm.media.editDraft(row, edit) } })
            val pictures = remember(draft) { draft.filter { it.mime.startsWith("image/") } }
                if (!imageMode && pictures.isNotEmpty() && settings?.seesImages() != false) {
                    // A vision model reads the photos itself; their full OCR text goes along only when asked for here.
                    val full = pictures.all { it.includeOcr }
                    FilterChip(selected = full, enabled = !locked,
                        onClick = { vm.changeMedia { vm.media.dao.setDraftOcr(chat, !full) } },
                        label = { Text(tr("Приложить полный текст OCR"), fontSize = 13.sp) },
                        leadingIcon = if (full) { { Symbol(Glyph.Check, color = Accent, size = 15.dp) } } else null,
                        shape = CircleShape, border = null,
                        colors = FilterChipDefaults.filterChipColors(containerColor = Raised.copy(alpha = .6f), selectedContainerColor = Raised,
                            labelColor = Muted, selectedLabelColor = Paper, disabledSelectedContainerColor = Raised.copy(alpha = .6f)),
                        modifier = Modifier.padding(start = 12.dp, top = 8.dp))
                }
            }
        }
        AnimatedVisibility(!recording && editing != 0L, enter = fadeIn(tween(200)) + expandVertically(), exit = fadeOut(tween(100)) + shrinkVertically()) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Symbol(Glyph.Edit, color = Accent, size = 16.dp)
                Text(tr("Изменение сообщения: начнётся новая ветка"), Modifier.weight(1f).padding(start = 8.dp),
                    color = Muted, fontSize = 13.sp, maxLines = 2)
                ToolButton(Glyph.Close, tr("Отменить изменение"), vm::cancelEdit, enabled = !sending, size = 18.dp)
            }
        }
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            // Keep one input connection alive as the bar changes shape, including during dictation.
            BasicTextField(text, { edited ->
                if (!recording && edited != vm.input.value) {
                    voice.newPhrase()
                    vm.input.value = edited
                }
            }, Modifier.fillMaxWidth().padding(inside)
                .alpha(if (recording) 0f else 1f)
                .focusRequester(focus).onFocusChanged { focused = it.isFocused; onFocus(it.isFocused) }
                .semantics { contentDescription = tr("Сообщение") },
                maxLines = if (recording) 1 else 6,
                textStyle = TextStyle(color = Paper, fontFamily = KentoSans, fontSize = 16.5.sp, lineHeight = 23.sp),
                cursorBrush = SolidColor(Accent),
                decorationBox = { field ->
                    Box {
                        if (text.isEmpty()) Text(when {
                            imageMode && draft.isNotEmpty() -> tr("Что изменить на фото?")
                            imageMode -> tr("Опишите изображение")
                            else -> tr("Спросить Kento")
                        }, Modifier.fillMaxWidth(), color = Muted, fontSize = 16.5.sp, lineHeight = 23.sp,
                            textAlign = if (expanded) TextAlign.Start else TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        field()
                    }
                })

            if (!recording) {
                Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(48.dp).padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    MediaPicker(vm, ready && !locked, choose, startVoice)
                    Box(Modifier.weight(1f)) {
                        androidx.compose.animation.AnimatedVisibility(expanded, enter = fadeIn(tween(180, 65)), exit = fadeOut(tween(75))) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (imageMode) ComposerButton(Glyph.Art, tr("Выйти из генерации изображений"),
                                    { vm.setImageMode(false) }, enabled = !sending, tint = Accent)
                                Row(Modifier.weight(1f, fill = false).height(44.dp).clip(CircleShape)
                                    .clickable(enabled = settings != null, onClick = choose)
                                    .semantics { contentDescription = if (imageMode) tr("Модель изображений") else tr("Модель и рассуждения") }
                                    .padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    val model = if (imageMode) imageApi.option(draft.size)?.name ?: tr("Выбрать модель")
                                        else settings?.let { it.option()?.name?.ifBlank { it.model } ?: it.model }.orEmpty().ifBlank { tr("Модель") }
                                    Text(model, Modifier.weight(1f, fill = false), color = Paper, fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val effort = settings?.effort().orEmpty()
                                    if (!imageMode && effort.isNotEmpty()) Text(effortName(effort), color = Color(0xFFC6C6C6),
                                        fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    ComposerButton(Glyph.Mic, tr("Включить микрофон"), startVoice, enabled = ready && !locked,
                        longClick = voice::openVoice)
                    AnimatedVisibility(showSend, enter = fadeIn() + expandHorizontally() + scaleIn(initialScale = .65f),
                        exit = fadeOut(tween(90)) + shrinkHorizontally() + scaleOut(targetScale = .65f)) {
                        ComposerButton(if (sending) Glyph.Stop else Glyph.Up, if (sending) tr("Остановить") else tr("Отправить"),
                            if (sending) vm::stop else send, enabled = sending || (ready && !importing && settings != null &&
                                (text.isNotBlank() || !imageMode && draft.isNotEmpty())), fill = ActionBlue)
                    }
                }
            }
            androidx.compose.animation.AnimatedVisibility(recording, Modifier.align(Alignment.Center),
                enter = fadeIn(tween(140)) + scaleIn(tween(200), initialScale = .94f), exit = fadeOut(tween(80))) {
                VoiceBar(voice)
            }
        }
    }
}

@Composable
internal fun rememberStartDictation(voice: ChatDictation): () -> Unit {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val recordAudio = Manifest.permission.RECORD_AUDIO
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) voice.start()
        else if (!granted) voice.issue = tr("Разрешите Kento доступ к микрофону")
    }
    return {
        if (context.checkSelfPermission(recordAudio) == PackageManager.PERMISSION_GRANTED) voice.start()
        else permission.launch(recordAudio)
    }
}

@Composable
internal fun ComposerButton(icon: Glyph, label: String, click: () -> Unit, enabled: Boolean = true,
    tint: Color = Paper, fill: Color = Color.Transparent, longClick: (() -> Unit)? = null) {
    Box(Modifier.size(44.dp).clip(CircleShape).combinedClickable(enabled = enabled, role = Role.Button, onClick = click,
        onLongClickLabel = if (longClick != null) tr("Голосовой режим") else null, onLongClick = longClick)
        .alpha(if (enabled) 1f else .45f), contentAlignment = Alignment.Center) {
        Box(Modifier.size(32.dp).background(fill, CircleShape), contentAlignment = Alignment.Center) {
            Symbol(icon, label, tint, if (fill == Color.Transparent) 24.dp else 21.dp)
        }
    }
}

@Composable
private fun VoiceBar(voice: ChatDictation) {
    Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        ComposerButton(Glyph.Close, tr("Отменить диктовку"), voice::cancel, fill = Raised)
        val levels = remember { FloatArray(64) }
        var samples by remember { mutableIntStateOf(0) }
        LaunchedEffect(voice.finishing) {
            while (voice.listening) {
                levels[samples % levels.size] = voice.level
                samples++
                delay(65)
            }
        }
        Canvas(Modifier.weight(1f).height(28.dp).semantics { contentDescription = tr("Говори…") }) {
            val count = (size.width / 5.5.dp.toPx()).toInt().coerceIn(1, levels.size)
            val step = size.width / count
            val mid = size.height / 2
            val total = samples
            repeat(count) { i ->
                val pos = total - count + i
                val height = if (pos < 0) 0f else levels[pos % levels.size] * (mid - 2.dp.toPx())
                val x = step * (i + .5f)
                drawLine(if (pos < 0) Color(0xFF595959) else Muted, Offset(x, mid - height), Offset(x, mid + height),
                    strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
            }
        }
        if (voice.finishing) Box(Modifier.size(44.dp).semantics { contentDescription = tr("Распознаю…") },
            contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(17.dp), color = Paper, strokeWidth = 2.dp)
        } else ComposerButton(Glyph.Stop, tr("Отключить микрофон"), { voice.stop() }, fill = Raised)
        ComposerButton(Glyph.Up, tr("Отправить"), { voice.stop(send = true) }, enabled = voice.listening, fill = ActionBlue)
    }
}

@Composable
internal fun Round(icon: Glyph, label: String, action: () -> Unit, enabled: Boolean = true, background: Color = SurfaceHigh,
    tint: Color = Paper, iconSize: Dp = 20.dp, role: Role = Role.Button) {
    // In the glass theme the plain buttons are panes of glass, the primary one milky glass, coloured ones tinted glass.
    val look = when {
        !LocalGlass.current -> Modifier.clip(CircleShape).background(background)
        background == Paper -> Modifier.lightGlass(CircleShape)
        background == SurfaceHigh || background == Raised -> Modifier.glass(CircleShape)
        else -> Modifier.glass(CircleShape, tint = background.copy(alpha = 1f)).background(background.copy(alpha = background.alpha * .85f), CircleShape)
    }
    Box(Modifier.size(44.dp).then(look)
        .clickable(enabled = enabled, role = role, onClick = action), contentAlignment = Alignment.Center) {
        Symbol(icon, label, if (enabled) tint else tint.copy(alpha = .45f), iconSize)
    }
}
