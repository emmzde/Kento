package dev.kento.feature.chat

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.net.friendlyError
import dev.kento.data.settings.ProfileBook
import kotlinx.coroutines.CancellationException

@Composable
internal fun VoiceReadAction(text: String, dismiss: () -> Unit) {
    val voice = (LocalContext.current.applicationContext as? DictationHost)?.dictation ?: return
    DropdownMenuItem(text = { Text(tr("Озвучить")) },
        onClick = { dismiss(); voice.readAloud(text) }, leadingIcon = { Symbol(Glyph.Wave) })
}

@Composable
internal fun VoiceOverlay(vm: ChatViewModel, composer: FocusRequester) {
    val voice = vm.voice
    val chat by vm.activeId.collectAsStateWithLifecycle()
    val book by vm.book.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    var show by remember(chat) { mutableStateOf(false) }
    var captured by rememberSaveable { mutableStateOf("") }
    var targetChat by rememberSaveable { mutableStateOf("") }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val name = captured
        val id = targetChat
        captured = ""
        targetChat = ""
        if (name.isNotEmpty()) {
            if (ok && id == vm.activeId.value) vm.changeMedia { vm.media.acceptCapture(id, name) }
            else vm.media.captureFile(name).delete()
        }
    }
    val request = voice.entry
    val reading = voice.readText
    LaunchedEffect(request, chat) {
        if (request == null || chat != vm.activeId.value) return@LaunchedEffect
        when (request) {
            QuickEntry.NEW, QuickEntry.ASSIST -> {
                show = false
                // Layout and the editable field must have joined the same composition.
                withFrameNanos { }
                runCatching { composer.requestFocus() }
            }
            QuickEntry.VOICE -> { focus.clearFocus(); show = true }
            QuickEntry.CAMERA -> {
                show = false
                focus.clearFocus()
                try {
                    val target = vm.media.cameraTarget()
                    captured = target.name
                    targetChat = chat
                    camera.launch(FileProvider.getUriForFile(context, context.packageName + ".capture", target))
                } catch (_: RuntimeException) {
                    if (captured.isNotEmpty()) vm.media.captureFile(captured).delete()
                    captured = ""
                    targetChat = ""
                    vm.problem.value = tr("На устройстве нет приложения для этого действия")
                }
            }
        }
        if (voice.entry == request) voice.entry = null
    }
    val options = book ?: return
    if (show || reading != null) {
        VoiceSheet(vm, options, reading) {
            voice.readText = null
            show = false
        }
    }
}

private fun Context.unlocked() = !getSystemService(KeyguardManager::class.java).isDeviceLocked

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceSheet(vm: ChatViewModel, book: ProfileBook, reading: String?, leave: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val session = remember { VoiceSession(context, vm, book) }
    val stage by session.stage.collectAsStateWithLifecycle()
    val caption by session.caption.collectAsStateWithLifecycle()
    val echo by session.acousticEcho.collectAsStateWithLifecycle()
    val needsMicrophone = reading == null
    var active by remember { mutableStateOf(!needsMicrophone) }
    var error by remember { mutableStateOf<String?>(null) }
    var granted by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) granted = true else error = tr("Разрешите Kento доступ к микрофону")
    }
    val life by lifecycle.currentStateFlow.collectAsState()
    LaunchedEffect(granted, life) {
        if (granted && life == Lifecycle.State.RESUMED) {
            granted = false
            if (context.unlocked()) active = true
        }
    }
    // No speech or recording across screen lock, another app or a phone call; do not resume automatically.
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && active) {
                active = false
                if (!needsMicrophone) leave()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        if (!context.unlocked() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            active = false
            return@LaunchedEffect
        }
        val audio = context.getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setOnAudioFocusChangeListener { if (it < 0) { active = false; if (!needsMicrophone) leave() } }
            .build()
        try {
            if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                error = tr("Звук сейчас занят другим приложением.")
                return@LaunchedEffect
            }
            if (reading != null) {
                readResponse(context, reading, book, vm.voiceChat())
                leave()
            } else session.run()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: SecurityException) { error = tr("Разрешите Kento доступ к микрофону") }
        catch (issue: Exception) { error = friendlyError(issue) }
        finally {
            audio.abandonAudioFocusRequest(focus)
            active = false
        }
    }

    val live = session.live
    val tts = book.forRole("tts")
    val missing = needsMicrophone && live == null && !book.speech.configured && !hasLocalVoiceInput(context)
    val state by dev.kento.data.media.SpeechModel.state.collectAsStateWithLifecycle()
    val requiresDownload = missing && state != dev.kento.data.media.SpeechModel.State.Ready
    ModalBottomSheet(onDismissRequest = leave, containerColor = Panel,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Glyph.Wave, color = Accent, size = 26.dp)
                Text(if (needsMicrophone) tr("Голосовой режим") else tr("Озвучка"),
                    Modifier.weight(1f), color = Paper, fontSize = 21.sp)
                ToolButton(Glyph.Close, tr("Закрыть"), leave)
            }
            if (needsMicrophone && live != null) {
                Hint(tr("Отдельный разговор без истории чата. Звук передаётся в {0} до остановки.", live.model))
            } else {
                if (needsMicrophone) {
                    Hint(if (book.speech.configured) tr("Запись передаётся в {0}. Распознанные фразы отправляются в этот чат.", book.speech.model)
                        else tr("Речь распознаётся на устройстве. Фразы отправляются в этот чат."))
                }
                Hint(if (tts == null) tr("Озвучка на устройстве") else tr("Текст для озвучки передаётся в {0}.", tts.model))
            }
            if (requiresDownload) SpeechModelCard(true, leave)
            if (active) {
                val title = if (!needsMicrophone) tr("Озвучиваю…") else when (stage) {
                    VoiceStage.CONNECTING -> tr("Подключение…")
                    VoiceStage.LISTENING -> tr("Слушаю…")
                    VoiceStage.RECOGNIZING -> tr("Распознаю…")
                    VoiceStage.THINKING -> tr("Kento думает")
                    VoiceStage.READING -> tr("Озвучиваю…")
                }
                Notice(title, tone = Tone.Info)
                if (caption.isNotBlank()) Text(caption, color = Muted, fontSize = 15.sp, maxLines = 5, overflow = TextOverflow.Ellipsis)
                if (needsMicrophone && echo == false) Hint(tr("Эхоподавление недоступно. Лучше использовать наушники."))
                if (needsMicrophone && live == null && stage == VoiceStage.READING)
                    CardAction(tr("Прервать озвучку"), session::interrupt)
                CardAction(if (needsMicrophone) tr("Завершить разговор") else tr("Остановить озвучку"), leave)
            } else {
                error?.let { Notice(it, pulse = false) }
                if (needsMicrophone && !requiresDownload) CardAction(tr("Начать разговор"), {
                    error = null
                    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                        granted = true
                    else permission.launch(Manifest.permission.RECORD_AUDIO)
                })
                if (!needsMicrophone) CardAction(tr("Закрыть"), leave)
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}
