package dev.kento.feature.chat

import dev.kento.core.text.tr

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.data.settings.modelDetails
import dev.kento.core.ui.*
import dev.kento.data.db.Attachment
import dev.kento.data.db.Message
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Where the chat screen can send the user. Each target is a full screen of its own. */
class ChatRoutes(
    val settings: () -> Unit,
    val dossier: () -> Unit,
    val recents: (search: Boolean) -> Unit,
    val connection: () -> Unit = settings,
    val spending: () -> Unit = settings
)

@Composable
fun ChatScreen(vm: ChatViewModel, routes: ChatRoutes) {
    val profile by vm.settings.collectAsStateWithLifecycle()
    val chatRow by vm.conversation.collectAsStateWithLifecycle()
    val profiles by vm.book.collectAsStateWithLifecycle()
    val imageMode by vm.imageMode.collectAsStateWithLifecycle()
    val images by vm.images.collectAsStateWithLifecycle()
    LaunchedEffect(imageMode, images.apiKey, images.connectionId, images.baseUrl) {
        if (imageMode) vm.refreshImages()
    }
    val page by vm.page.collectAsStateWithLifecycle()
    val id by vm.activeId.collectAsStateWithLifecycle()
    val ready by vm.ready.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val problem by vm.problem.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var restoreHistory by rememberSaveable { mutableStateOf(false) }
    val drawer = remember(scope) { HistoryMotion(scope, initiallyOpen = restoreHistory) }
    fun leaveHistory(navigate: () -> Unit) {
        drawer.close()
        navigate()
    }
    var focused by remember { mutableStateOf(false) }
    val search by vm.search.collectAsStateWithLifecycle()
    // Never arm the pull until the first draft state arrives. Typing within a non-empty draft
    // must not recompose the entire message list.
    val draftEmpty by remember(vm) { vm.input.map { it.isEmpty() }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = false)
    // Cancelling an edit after deleting its text keeps the draft empty. Observe the edit
    // itself as well, or the gesture can remain disabled until the next unrelated update.
    val editing by vm.editing.collectAsStateWithLifecycle()
    val media by vm.attachments.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val voice = vm.voice
    val recording = voice.listening || voice.finishing
    val startVoice = rememberStartDictation(voice)
    var picker by rememberSaveable { mutableStateOf(false) }
    var allModels by rememberSaveable { mutableStateOf(false) }
    var memoryOptions by rememberSaveable { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var spending by remember { mutableStateOf(false) }
    var fileLibrary by rememberSaveable { mutableStateOf(false) }
    var finding by rememberSaveable(id) { mutableStateOf(false) }
    val export = rememberChatExport(vm)
    val askNotifications = rememberNotificationAsk()
    val feedback = LocalHapticFeedback.current
    val focus = LocalFocusManager.current
    val composer = remember { FocusRequester() }
    VoiceOverlay(vm, composer)
    val loaded = page.id == id
    val rows = if (loaded) page.rows else emptyList()
    val temporary = chatRow?.takeIf { it.id == id }?.temporary == true
    val idle = ready && !sending && !recording && !importing
    val title = history.firstOrNull { it.id == id }?.title.takeIf { rows.isNotEmpty() }.orEmpty()
    val startNew = {
        vm.newChat()
        drawer.close()
        scope.launch { runCatching { composer.requestFocus() } }
        Unit
    }
    val submit: () -> Unit = {
        focus.clearFocus()
        if (!imageMode && profile?.model.isNullOrBlank()) routes.connection()
        else {
            feedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            askNotifications()
            vm.send()
        }
    }
    LaunchedEffect(voice.sendResult) {
        val words = voice.sendResult ?: return@LaunchedEffect
        voice.sendResult = null
        if (idle && words == vm.input.value) submit()
    }
    // Returning from Settings restores the menu and its backdrop in the same frame.
    LaunchedEffect(Unit) { restoreHistory = false }
    BackHandler(recording, onBack = voice::cancel)
    BackHandler(drawer.opening, onBack = drawer::close)

    val bubble by vm.bubble.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalBubble provides BubbleTone.of(bubble)) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Night)
        .draggable(rememberDraggableState(drawer::drag), Orientation.Horizontal, enabled = !recording,
            onDragStarted = { focus.clearFocus() }, onDragStopped = { drawer.settle(it) })) {
        val density = LocalDensity.current
        drawer.width = with(density) { maxWidth.toPx().coerceAtLeast(1f) }
        Screen(Modifier.fillMaxSize().softBackdrop(14.dp) {
            // Release the blur before the menu fades away, including when a swipe reverses.
            val strength = ((drawer.progress - .2f) / .8f).coerceAtLeast(0f)
            strength * strength
        }.graphicsLayer {
            scaleX = 1f - drawer.progress * .05f
            scaleY = scaleX
        }.then(if (drawer.visible) Modifier.clearAndSetSemantics { } else Modifier)) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                Box(Modifier.fillMaxWidth().height(68.dp).padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
                    CircleButton(Glyph.Menu, tr("История чатов"), { focus.clearFocus(); drawer.open() }, !recording, size = 24.dp)
                    if (temporary) Text(tr("Временный чат"), Modifier.align(Alignment.CenterStart).padding(start = 52.dp)
                        .widthIn(max = 124.dp), color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.align(Alignment.CenterEnd).height(44.dp).surface(CircleShape, SurfaceHigh, outline = true)
                        .animateContentSize(tween(240, easing = EaseOutCubic)), verticalAlignment = Alignment.CenterVertically) {
                        PillIcon(Glyph.Wave, tr("Диктовка"), startVoice, idle, 23.dp, longClick = voice::openVoice)
                        if ((search || rows.isEmpty() && focused) && !imageMode) {
                            PillIcon(Glyph.Globe, if (search) tr("Выключить веб-поиск") else tr("Включить веб-поиск"),
                                vm::toggleSearch, idle, 22.dp, if (search) Accent else Paper)
                        }
                        if (rows.isNotEmpty() || focused || temporary || menu) {
                            Box {
                                PillIcon(Glyph.More, tr("Ещё"), { menu = true }, idle, 24.dp)
                                DropdownMenu(menu, { menu = false }, containerColor = menuColor, shape = RoundedCornerShape(22.dp)) {
                                    DropdownMenuItem(text = { Text(tr("Новый чат")) },
                                        onClick = { menu = false; startNew() }, leadingIcon = { Symbol(Glyph.New) })
                                    DropdownMenuItem(text = { Text(tr("Новый временный чат")) },
                                        onClick = { menu = false; vm.newTemporary() }, leadingIcon = { Symbol(Glyph.Clock) })
                                    if (!temporary) DropdownMenuItem(text = { Text(tr("Память в этом чате")) },
                                        onClick = { menu = false; memoryOptions = true }, leadingIcon = { Symbol(Glyph.Brain) })
                                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Line)
                                    if (title.isNotBlank()) Text(title, Modifier.padding(horizontal = 16.dp, vertical = 10.dp).widthIn(max = 240.dp),
                                        color = Muted, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    DropdownMenuItem(text = { Text(tr("Голосовой режим")) },
                                        onClick = { menu = false; voice.openVoice() }, leadingIcon = { Symbol(Glyph.Wave) })
                                    val pinned = history.any { it.id == id && it.pinned }
                                    if (history.any { it.id == id }) DropdownMenuItem(text = { Text(if (pinned) tr("Открепить") else tr("Закрепить")) },
                                        onClick = { menu = false; vm.pin(id, !pinned) },
                                        leadingIcon = { Symbol(Glyph.Pin, color = Paper, size = 18.dp) })
                                    if (rows.isNotEmpty()) DropdownMenuItem(text = { Text(tr("Посмотреть расход")) }, onClick = { menu = false; spending = true },
                                        leadingIcon = { Symbol(Glyph.Gauge, color = Paper, size = 18.dp) })
                                    if (rows.isNotEmpty()) DropdownMenuItem(text = { Text(tr("Найти в чате")) },
                                        onClick = { menu = false; finding = true }, leadingIcon = { Symbol(Glyph.Search) })
                                    if (!temporary && rows.isNotEmpty()) DropdownMenuItem(text = { Text(tr("Экспортировать")) }, onClick = { menu = false; export(listOf(id)) },
                                        leadingIcon = { Symbol(Glyph.Download, color = Paper, size = 18.dp) })
                                    if (rows.isNotEmpty() || temporary) DropdownMenuItem(text = { Text(tr("Удалить чат"), color = Warning) }, onClick = { menu = false; deleting = id },
                                        leadingIcon = { Symbol(Glyph.Trash, color = Warning, size = 18.dp) })
                                }
                            }
                        }
                    }
                }
                val mode = when { !ready || !loaded -> Stage.Loading; rows.isEmpty() -> Stage.Empty; else -> Stage.Talk }
                AnimatedContent(id to mode, Modifier.weight(1f).fillMaxWidth(), contentKey = { it }, label = "chat",
                    transitionSpec = {
                        if (initialState.first == targetState.first && targetState.second == Stage.Talk)
                            fadeIn(tween(260, 110)) togetherWith (fadeOut(tween(150)) + scaleOut(tween(220), targetScale = .96f))
                        else (fadeIn(tween(260, 70)) + scaleIn(tween(360, easing = EaseOutCubic), initialScale = .965f)) togetherWith
                            fadeOut(tween(140))
                    }) { (chat, stage) ->
                    when (stage) {
                        Stage.Empty -> Greeting()
                        Stage.Talk -> {
                            // Only hold the outgoing page while this particular chat animates out.
                            val held = remember(chat) { Held() }
                            if (chat == id && loaded) { held.rows = rows; held.more = page.hasMore }
                            val shownRows = held.rows
                            val hasMore = held.more
                            val canPull = idle && chat == id && !focused && draftEmpty && !imageMode &&
                                editing == 0L && media.none { it.chatId == chat && it.messageId == null }
                            PullForNewChat(canPull, startNew) {
                                ChatRenderScope(chat) {
                                    Messages(vm, shownRows, media, hasMore, if (idle && chat == id) vm::regenerate else null)
                                }
                            }
                        }
                        Stage.Loading -> Box(Modifier.fillMaxSize())
                    }
                }
                SpeechModelCard(vm.voice.needsModel) { vm.voice.needsModel = false }
                ChatNotices(vm, rows, routes)
                ToolApprovalCard(id)
                ResearchBadge(vm)
                val notice = problem ?: vm.voice.issue
                var shownNotice by remember { mutableStateOf("") }
                if (notice != null) shownNotice = notice
                AnimatedVisibility(notice != null, enter = fadeIn(tween(220)) + expandVertically(), exit = fadeOut(tween(160)) + shrinkVertically()) {
                    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 16.dp)
                        .background(Color(0xFF1F1F1F), RoundedCornerShape(5.dp)).padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(shownNotice, Modifier.weight(1f), color = Paper, fontSize = 14.sp, lineHeight = 19.sp)
                        ToolButton(Glyph.Close, tr("Закрыть"), { vm.problem.value = null; voice.issue = null })
                    }
                }
                PromptSuggestions(vm)
                Composer(vm, profile, sending, ready, composer, startVoice, { focused = it },
                    choose = { focus.clearFocus(); if (!imageMode) vm.refreshModels(); picker = true }, send = submit)
            }
        }
        if (drawer.visible) {
            Box(Modifier.fillMaxSize().graphicsLayer {
                alpha = drawer.progress
                translationX = (drawer.progress - 1f) * 58.dp.toPx()
            }.clickable(remember { MutableInteractionSource() }, indication = null, onClick = drawer::close)) {
                HistoryDrawer(history.filterNot { it.archived }, id, idle, vm, home = drawer::close,
                    select = { vm.select(it); drawer.close() }, newChat = startNew,
                    settings = { restoreHistory = true; routes.settings() },
                    dossier = { leaveHistory(routes.dossier) },
                    openFiles = { leaveHistory { fileLibrary = true } },
                    showAll = { leaveHistory { routes.recents(false) } },
                    search = { leaveHistory { routes.recents(true) } }, pin = vm::pin,
                    delete = { id -> deleting = id })
            }
        }
    }
    }
    deleting?.let { chat -> DeleteChatDialog({ vm.delete(chat); deleting = null }, { deleting = null }) }
    if (spending) SpendingSheet(vm, id) { spending = false }
    if (memoryOptions) MemoryOptions(chatRow?.memoryMode ?: "inherit", vm::memoryMode) { memoryOptions = false }
    if (allModels) ChatModelList(vm, null) { allModels = false }
    if (fileLibrary) FileLibrary(vm) { fileLibrary = false }
    if (finding) ChatSearch(vm, id) { finding = false }
    val broken by vm.settingsBroken.collectAsStateWithLifecycle()
    var later by rememberSaveable { mutableStateOf(false) }
    if (broken && !later) AlertDialog(onDismissRequest = { later = true }, containerColor = Panel, shape = RoundedCornerShape(28.dp),
        title = { Text(tr("Настройки не открываются")) },
        text = { Text(tr("Android не смог расшифровать сохранённые подключения. Так бывает после смены блокировки экрана ") +
            tr("или восстановления телефона. Переписка и досье на месте. Сбросьте настройки и заново введите API-ключ."), color = Muted) },
        confirmButton = { TextButton({ vm.resetSettings { later = true; routes.settings() } }) { Text(tr("Сбросить"), color = Warning) } },
        dismissButton = { TextButton({ later = true }) { Text(tr("Позже")) } })
    if (picker) profile?.let { s ->
        if (imageMode) ImageModelPicker(vm) { picker = false }
        else {
            val options = remember(s) { s.chatOptions() }
            ModelPicker(s.model, options.map { it.id }, s.effort().orEmpty(), s.reasoning(), { picker = false },
                names = options.associate { it.id to it.name }, details = s.copy(catalog = options).modelDetails(),
                pickModel = { next -> vm.choose(next); picker = false },
                pickEffort = { vm.chooseEffort(it); picker = false },
                onAllModels = { picker = false; allModels = true },
                extra = if (profiles?.assistants.isNullOrEmpty()) null else { { AssistantPicker(vm) { picker = false } } })
        }
    }
}

private enum class Stage { Loading, Empty, Talk }

/** Keeps the last rows of a chat so its exit animation does not flash empty after the page moved on. */
private class Held { var rows: List<Message> = emptyList(); var more = false }

/** A horizontal drag reveals the history over the chat. Release velocity settles the transition. */
private class HistoryMotion(private val scope: CoroutineScope, initiallyOpen: Boolean) {
    var width = 1f
    var progress by mutableFloatStateOf(if (initiallyOpen) 1f else 0f)
        private set
    var opening by mutableStateOf(initiallyOpen)
        private set
    private var motion: Job? = null
    val visible by derivedStateOf { opening || progress > .01f }

    fun drag(delta: Float) {
        motion?.cancel()
        progress = (progress + delta / width).coerceIn(0f, 1f)
        opening = progress > 0f
    }

    fun settle(velocity: Float) = move(when {
        velocity > 900f -> true
        velocity < -900f -> false
        else -> progress > .5f
    }, velocity / width)

    fun open() = move(true)
    fun close() = move(false)

    private fun move(open: Boolean, velocity: Float = 0f) {
        motion?.cancel()
        opening = open
        val target = if (open) 1f else 0f
        if (progress == target) return
        motion = scope.launch {
            animate(progress, target, velocity, spring(dampingRatio = 1f, stiffness = 420f, visibilityThreshold = .01f)) { value, _ ->
                progress = value.coerceIn(0f, 1f)
            }
        }
    }
}

@Composable
internal fun DeleteChatDialog(confirm: () -> Unit, dismiss: () -> Unit, count: Int = 1) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(if (count == 1) tr("Удалить чат?") else tr("Удалить чаты: {0}?", count)) },
        containerColor = Panel, shape = RoundedCornerShape(28.dp),
        text = { Text(if (count == 1) tr("Переписка и её вложения исчезнут с устройства.")
            else tr("Эти переписки и их вложения исчезнут с устройства. Отменить удаление нельзя."), color = Muted) },
        confirmButton = { TextButton(confirm) { Text(tr("Удалить"), color = Warning) } },
        dismissButton = { TextButton(dismiss) { Text(tr("Отмена")) } })
}

@Composable
private fun Messages(vm: ChatViewModel, rows: List<Message>, media: List<Attachment>, more: Boolean, regenerate: ((Long) -> Unit)?) {
    val live = vm.live
    val branches by vm.choices.collectAsStateWithLifecycle()
    val filesByMessage = remember(media) { media.groupBy(Attachment::messageId) }
    var compare by remember { mutableStateOf<Message?>(null) }
    compare?.let { ChatModelList(vm, it) { compare = null } }
    val progress = vm.progress
    // The bottom is index zero. A growing reply stays anchored until the reader scrolls away.
    val scroll = rememberLazyListState()
    val target by vm.searchTarget.collectAsStateWithLifecycle()
    LaunchedEffect(target, rows) {
        val wanted = target ?: return@LaunchedEffect
        // Wait for the page limit to grow before jumping to an older result.
        val index = rows.indexOfFirst { it.id == wanted }
        if (index >= 0) {
            scroll.scrollToItem(index)
            vm.searchTarget.compareAndSet(wanted, null)
        }
    }
    var displayedNewest by rememberSaveable { mutableLongStateOf(0L) }
    val newest = rows.firstOrNull()?.id ?: 0L
    LaunchedEffect(newest) {
        if (displayedNewest > 0 && newest != displayedNewest && target == null) {
            if (scroll.firstVisibleItemIndex > 4) scroll.scrollToItem(0) else scroll.animateScrollToItem(0)
        }
        displayedNewest = newest
    }
    LazyColumn(Modifier.fillMaxSize().scrollEdges({ scroll.canScrollForward }, { scroll.canScrollBackward }),
        state = scroll, reverseLayout = true,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp, Alignment.Top)) {
        itemsIndexed(rows, key = { _, item -> item.id }, contentType = { _, item -> item.role }) { index, message ->
            val retry = regenerate?.takeIf { message.id == newest && message.role == "assistant" && message.state != "active" }
            // Rows are newest first. Never turn an image-generation prompt into a paid text request
            // just because the user tried to edit a picture. Image editing belongs to its own picker.
            val question = message.role == "user" && regenerate != null &&
                rows.getOrNull(index - 1)?.let { it.imageGeneration && it.parentId == message.id } != true
            Box(Modifier.animateItem(fadeInSpec = tween(320), placementSpec = null, fadeOutSpec = tween(120))) {
                Column {
                    val files = filesByMessage[message.id].orEmpty()
                    if (message.imageGeneration) {
                        // Only a picture that finished while on screen develops; history shows pictures at once.
                        val painted = remember(message.id) { mutableStateOf(false) }
                        if (message.state == "active") painted.value = true
                        if (message.state == "active") ImageWaiting()
                        else if (message.state == "done" && files.isEmpty()) Text(tr("Изображение удалено"), color = Muted)
                        else if (message.state == "done") files.forEach { GeneratedImage(vm.media, it, reveal = painted.value) }
                        else MessageRow(message, live, progress, retry?.let { { it(message.id) } }, trail = vm.trail, skip = vm::skipSearch)
                    } else {
                        if (files.isNotEmpty()) SentAttachments(vm.media, files, message.role == "user")
                        MessageRow(message, live, progress, retry?.let { { it(message.id) } },
                            edit = if (question) { { vm.startEdit(message) } } else null,
                            compare = if (question) { { compare = message } } else null,
                            again = if (message.role == "assistant" && regenerate != null) { { regenerate(message.id) } } else null,
                            vm = vm, trail = vm.trail, skip = vm::skipSearch)
                    }
                    val alternatives = branches.alternatives(message.id)
                    if (alternatives.isNotEmpty()) BranchControls(vm, message, alternatives, regenerate != null)
                }
            }
        }
        if (more) item { TextButton(onClick = vm::older, modifier = Modifier.fillMaxWidth()) { Text(tr("Ранние сообщения"), color = Muted) } }
    }
}

@Composable
private fun PillIcon(icon: Glyph, label: String, action: () -> Unit, enabled: Boolean, size: androidx.compose.ui.unit.Dp, tint: Color = Paper,
    longClick: (() -> Unit)? = null) {
    Box(Modifier.size(44.dp).clip(CircleShape).combinedClickable(enabled = enabled, onClick = action,
        onLongClickLabel = if (longClick != null) tr("Голосовой режим") else null, onLongClick = longClick), contentAlignment = Alignment.Center) {
        Symbol(icon, label, if (enabled) tint else Muted.copy(alpha = .45f), size)
    }
}

/**
 * Asks once, on the first message, whether Kento may notify when an answer is ready in the background
 * (Android 13+). A refusal is remembered and never asked again.
 */
@Composable
private fun rememberNotificationAsk(): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    return remember(launcher) {
        {
            val prefs = context.getSharedPreferences("kento.ui", android.content.Context.MODE_PRIVATE)
            if (android.os.Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("askedNotifications", false) &&
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                prefs.edit { putBoolean("askedNotifications", true) }
                runCatching { launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
    }
}
