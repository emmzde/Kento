package dev.kento.feature.settings

import dev.kento.core.text.tr

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.EaseInCubic
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.data.settings.modelDetails
import dev.kento.data.settings.displayName
import dev.kento.core.ui.*
import dev.kento.data.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class SettingsPage(val title: String) {
    Main(tr("Настройки")), Connection(tr("Подключение")), Models(tr("Модели")), Images(tr("Изображения")), Memory(tr("Память")), Search(tr("Веб-поиск")), Persona(tr("Инструкции")),
    Speech(tr("Распознавание речи")), Advanced(tr("Для продвинутых")), Journal(tr("Журнал ошибок")), Backup(tr("Резервная копия")),
    Tools(tr("Инструменты")), Assistants(tr("Ассистенты")), Prompts(tr("Библиотека промптов")),
    Spending(tr("Расходы и лимиты")), Privacy(tr("Конфиденциальность")), About(tr("О приложении"))
}

/** Swap full pages through the background. The header, list and search field travel as one. */
fun <T> AnimatedContentTransitionScope<T>.settingsTransition(forward: Boolean): ContentTransform {
    val direction = if (forward) 1 else -1
    val exit = fadeOut(tween(70, easing = LinearEasing)) +
        slideOutHorizontally(tween(70, easing = EaseInCubic)) { -direction * it / 12 }
    val enter = fadeIn(tween(135, delayMillis = 65, easing = EaseOutCubic)) +
        slideInHorizontally(tween(165, delayMillis = 65, easing = EaseOutCubic)) { direction * it / 5 }
    return (enter togetherWith exit).using(null)
}

// Keep the list measured across visits. Only the current detail page lives alongside it.
// The animation values are read by render layers, not by the composables or their layouts.
@Composable
private fun SettingsPages(page: SettingsPage, content: @Composable (SettingsPage) -> Unit) {
    val main = page == SettingsPage.Main
    val enter = tween<Float>(165, delayMillis = 65, easing = EaseOutCubic)
    val exit = tween<Float>(70, easing = LinearEasing)
    val listAlpha = animateFloatAsState(if (main) 1f else 0f, if (main) enter else exit, label = "settingsList")
    val detailAlpha = animateFloatAsState(if (main) 0f else 1f, if (main) exit else enter, label = "settingsDetail")
    val finishing by remember { derivedStateOf { detailAlpha.value > 0f } }
    var lastSection by remember { mutableStateOf(page) }
    if (!main) SideEffect { lastSection = page }

    @Composable
    fun Page(target: SettingsPage, opacity: State<Float>, direction: Int) {
        val active = target == page
        Box(Modifier.fillMaxSize().graphicsLayer {
            alpha = opacity.value
            // A completely hidden page also leaves the hit-test area.
            val shift = if (alpha == 0f) 1f else if (active) (1f - alpha) / 5f else (1f - alpha) / 12f
            translationX = direction * size.width * shift
        }.then(if (active) Modifier else Modifier.clearAndSetSemantics { })) { content(target) }
    }

    Box(Modifier.fillMaxSize().clipToBounds()) {
        Page(SettingsPage.Main, listAlpha, -1)
        if (!main || finishing) Page(if (main) lastSection else page, detailAlpha, 1)
    }
}

enum class SettingsStart { List, Connection, Spending }

@Composable
fun SettingsScreen(vm: SettingsEditor, back: () -> Unit, start: SettingsStart = SettingsStart.List) {
    val book by vm.book.collectAsStateWithLifecycle()
    val draft = book?.active
    val message by vm.message.collectAsStateWithLifecycle()
    val failed by vm.writeFailed.collectAsStateWithLifecycle()
    val restoring by vm.restoring.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var leaving by remember { mutableStateOf(false) }
    val initial = when (start) {
        SettingsStart.List -> SettingsPage.Main
        SettingsStart.Connection -> SettingsPage.Connection
        SettingsStart.Spending -> SettingsPage.Spending
    }
    var page by rememberSaveable(start) { mutableStateOf(initial) }
    var chooser by rememberSaveable { mutableStateOf<ModelSetting?>(null) }
    val focus = LocalFocusManager.current
    val up: () -> Unit = {
        focus.clearFocus()
        when {
            restoring || leaving -> Unit
            page != SettingsPage.Main && page != initial -> {
                vm.message.value = null
                page = SettingsPage.Main
            }
            query.isNotEmpty() -> query = ""
            else -> {
                leaving = true
                scope.launch {
                    if (failed || vm.flush()) back() else leaving = false
                }
            }
        }
    }
    BackHandler(onBack = up)
    LaunchedEffect(Unit) { vm.open() }
    // Keep the outgoing page populated until its fade ends.
    DisposableEffect(vm) { onDispose { if (leaving) vm.close() } }
    Screen(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        SettingsPages(page) { target ->
            Column(Modifier.fillMaxSize()) {
                ScreenBar(target.title, up, !restoring && !leaving) {
                    if (target == SettingsPage.Main) SettingsInfo { page = SettingsPage.Journal }
                }
                if (failed && target == page) {
                    Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("Не удалось сохранить настройки"), Modifier.weight(1f), color = Warning)
                        TextButton(vm::persist) { Text(tr("Повторить")) }
                    }
                }
                AnimatedVisibility(message != null && target == page, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                    var shown by remember { mutableStateOf(SettingsMessage("")) }
                    message?.let { shown = it }
                    val good = shown.good
                    Notice(shown.text, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp), tone = if (good) Tone.Info else Tone.Problem, pulse = !good)
                }
                val s = draft ?: return@Column
                val profiles = book ?: return@Column
                val scroll = rememberScrollState()
                Column(Modifier.weight(1f).fillMaxWidth().scrollEdges({ scroll.canScrollBackward }, { scroll.canScrollForward })
                    .verticalScroll(scroll).padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (target) {
                        SettingsPage.Main -> {
                            // Edits in a detail screen should not rebuild the list behind it.
                            val home = remember(if (page == target) profiles else null) { profiles }
                            MainPage(home.active, home, vm, query) {
                                focus.clearFocus()
                                page = it
                            }
                        }
                        SettingsPage.Connection -> Connections(profiles, vm)
                        SettingsPage.Models -> {
                            SectionLabel(tr("Чат"))
                            ChoiceGroup(Card) {
                                NavigationRow(tr("Основная модель"), s.model.ifBlank { tr("Выбрать") }) { focus.clearFocus(); if (!s.catalogLoaded) vm.check(); chooser = ModelSetting.Chat }
                                val reasoning = s.reasoning()
                                if (reasoning.any) {
                                    ChoiceDivider()
                                    NavigationRow(tr("Рассуждения"), reasoningLabel(s.effort().orEmpty(), reasoning)) { focus.clearFocus(); chooser = ModelSetting.Effort }
                                }
                            }
                            Hint(tr("Модель и уровень можно сменить и прямо в чате, нажав на её название."))
                            Roles(profiles, vm)
                        }
                        SettingsPage.Memory -> MemoryPage(profiles.forRole("background")?.let { it.copy(memoryModel = it.model) } ?: s, profiles.memory, vm) {
                            focus.clearFocus(); chooser = ModelSetting.Memory
                        }
                        SettingsPage.Search -> WebOptions(profiles.web, vm)
                        SettingsPage.Images -> ImagesPage(profiles.images, vm)
                        SettingsPage.Persona -> InstructionsPage(s, vm)
                        SettingsPage.Speech -> SpeechPage(profiles.speech, vm)
                        SettingsPage.Advanced -> {
                            key(s.id) { ConnectionDetails(profiles, vm) }
                            AdvancedPage(s, vm)
                            DirectoryUpdate(vm)
                        }
                        SettingsPage.Journal -> JournalPage()
                        SettingsPage.Backup -> BackupPage(vm)
                        SettingsPage.Tools -> ToolsPage(profiles, vm)
                        SettingsPage.Assistants -> AssistantsPage(profiles, vm)
                        SettingsPage.Prompts -> PromptsPage(profiles, vm)
                        SettingsPage.Spending -> SpendingPage(profiles, vm)
                        SettingsPage.Privacy -> PrivacyPage(profiles, vm)
                        SettingsPage.About -> AboutPage(profiles, vm)
                    }
                    Spacer(Modifier.height(28.dp))
                }
                if (target == SettingsPage.Main) {
                    SearchField(query, { query = it }, tr("Поиск в настройках"),
                        Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 12.dp))
                }
            }
        }
    }
    val s = draft
    chooser?.let { target ->
        if (s != null) {
            if (target == ModelSetting.Memory) {
                val profiles = book ?: return@let
                ModelTarget(profiles, tr("Фоновая модель"), profiles.roles["background"], { chooser = null }, role = "background")
                    { id, model -> vm.role("background", id, model) }
                return@let
            }
            ModelPicker(s.model, s.modelIds(), s.effort().orEmpty(), s.reasoning(),
                dismiss = { chooser = null },
                names = s.catalog.associate { it.id to it.name }, details = s.modelDetails(),
                start = if (target == ModelSetting.Effort) PickerPage.Effort else PickerPage.Models,
                pickModel = { id ->
                    vm.role("chat", s.id, id)
                    chooser = null
                },
                pickEffort = { value -> vm.edit { it.withEffort(value) }; chooser = null })
        }
    }
}

@Composable
private fun SettingsInfo(journal: () -> Unit) {
    val context = LocalContext.current
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    var open by remember { mutableStateOf(false) }
    Box {
        CircleButton(Glyph.Info, tr("О приложении"), { open = true }, size = 24.dp)
        SettingsMenu(open, { open = false }) {
            DropdownMenuItem(text = { Text(tr("Журнал ошибок")) }, onClick = { open = false; journal() },
                leadingIcon = { Symbol(Glyph.File) })
            HorizontalDivider(color = Line)
            Text("Kento $version", Modifier.padding(horizontal = 18.dp, vertical = 12.dp), color = Muted, fontSize = 14.sp)
        }
    }
}

private data class Entry(val page: SettingsPage, val icon: Glyph, val value: String = "", val subtitle: String = "",
    val keywords: String = "")

@Composable
private fun MainPage(s: Settings, book: dev.kento.data.settings.ProfileBook, vm: SettingsEditor, query: String,
    open: (SettingsPage) -> Unit) {
    val key = query.trim()
    fun matches(vararg labels: String) = labels.any { it.contains(key, ignoreCase = true) }
    val blocks = listOf(s.promptFormat, s.systemPrompt, s.promptValues).count(String::isNotBlank)
    val custom = !s.sampling().isDefault() || s.historyTokens != dev.kento.data.settings.HISTORY_TOKENS
    val groups = listOf(
        listOf(
            Entry(SettingsPage.Connection, Glyph.Plug, if (s.configured) s.displayName() else tr("Ключ не задан"),
                keywords = book.profiles.joinToString(" ") { it.displayName() } + " " + tr("API-ключ") + " " + tr("Подключения")),
            Entry(SettingsPage.Models, Glyph.Spark, s.option()?.name?.ifBlank { null } ?: s.model.ifBlank { tr("Не выбрана") },
                keywords = tr("Основная модель") + " " + tr("Рассуждения")),
            Entry(SettingsPage.Images, Glyph.Art, if (book.images.configured) host(book.images.baseUrl) else tr("Ключ не задан"),
                keywords = book.images.provider + " " + tr("API-ключ"))
        ),
        listOf(Entry(SettingsPage.Persona, Glyph.Person, if (blocks == 0) tr("Не заданы") else tr("Блоков: {0}", blocks),
            tr("Роль и формат") + ", " + tr("Характер").lowercase() + ", " + tr("Ценности и мотивация").lowercase(),
            tr("Дата и время"))),
        listOf(
            Entry(SettingsPage.Memory, Glyph.Book, if (book.memory.enabled) tr("Включена") else tr("Выключена"),
                keywords = tr("Фоновая модель") + " " + tr("Запоминать факты") + " " + tr("Досье")),
            Entry(SettingsPage.Search, Glyph.Globe, tr(book.web.engine), keywords = tr("Поисковик") + " Tavily Brave Serper Exa SearXNG DuckDuckGo"),
            Entry(SettingsPage.Speech, Glyph.Wave, if (book.speech.configured) tr("Облако") else tr("Офлайн"),
                keywords = "Whisper " + tr("Диктовка") + " " + tr("API-ключ")),
            Entry(SettingsPage.Tools, Glyph.Plug, keywords = "MCP " + tr("Навыки")),
            Entry(SettingsPage.Assistants, Glyph.Person, book.assistants.firstOrNull { it.id == book.activeAssistantId }?.name ?: "Kento"),
            Entry(SettingsPage.Prompts, Glyph.File, book.prompts.size.toString()),
            Entry(SettingsPage.Advanced, Glyph.Settings, if (custom) tr("Настроено") else "",
                tr("Температура, top P, штрафы, длина ответа, история"), "Seed Top K Min P JSON SOCKS5 " +
                    tr("Память чата") + " " + tr("Прокси") + " " + tr("Журнал запросов"))
        ),
        listOf(Entry(SettingsPage.Spending, Glyph.Gauge, keywords = tr("Баланс")),
            Entry(SettingsPage.Privacy, Glyph.Eye, keywords = tr("Блокировка приложения") + " " + tr("Удалить все данные")),
            Entry(SettingsPage.Backup, Glyph.Download, subtitle = tr("Чаты, вложения, досье и настройки в одном файле")),
            Entry(SettingsPage.Journal, Glyph.File), Entry(SettingsPage.About, Glyph.Info, keywords = tr("Проверить обновления")))
    )
    val results = groups.map { group ->
        group.filter { matches(it.page.title, it.subtitle, it.keywords, it.value) }
    }.filter { it.isNotEmpty() }
    Spacer(Modifier.height(4.dp))
    results.forEachIndexed { index, group ->
        if (index > 0) Spacer(Modifier.height(10.dp))
        ChoiceGroup(Card) {
            group.forEachIndexed { row, entry ->
                if (row > 0) ChoiceDivider()
                val connection = entry.page == SettingsPage.Connection
                NavigationRow(if (connection) tr("Подключения") else entry.page.title,
                    if (connection) Modifier.semantics { contentDescription = entry.page.title } else Modifier,
                    entry.value, entry.icon, entry.subtitle, trailing = Glyph.Right
                ) { open(entry.page) }
            }
        }
    }
    val all = matches(tr("Оформление"))
    val bubble = all || matches(tr("Цвет сообщений"))
    val glass = all || matches(tr("Жидкое стекло"))
    val language = all || matches(tr("Язык"), "English", "Русский")
    if (bubble || glass || language) {
        SectionLabel(tr("Оформление"))
        ChoiceGroup(Card) {
            if (bubble) BubblePicker(BubbleTone.of(book.bubble), vm::editBubble)
            if (glass) {
                if (bubble) ChoiceDivider()
                val context = LocalContext.current
                SwitchRow(tr("Жидкое стекло"), Appearance.glass, tr("Стеклянные панели и мягкий свет фона, как на iPhone"), Glyph.Spark) {
                    Appearance.setGlass(context, it)
                }
            }
            if (language) {
                if (glass || bubble) ChoiceDivider()
                LanguagePicker(vm)
            }
        }
    } else if (results.isEmpty()) Hint(tr("Совпадений нет"))
}

/** Interface language: system default, Russian or English. Saving restarts the app so every screen follows. */
@Composable
private fun LanguagePicker(vm: SettingsEditor) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val current = remember { dev.kento.core.text.I18n.choice(context) }
    val names = linkedMapOf(dev.kento.core.text.I18n.AUTO to tr("Как в системе"), dev.kento.core.text.I18n.RU to "Русский",
        dev.kento.core.text.I18n.EN to "English")
    Box {
        NavigationRow(tr("Язык"), names[current].orEmpty(), Glyph.Globe, trailing = Glyph.Down,
            subtitle = tr("Язык интерфейса. Приложение перезапустится.")) { if (!saving) open = true }
        Box(Modifier.align(Alignment.TopEnd)) {
            SettingsMenu(open, { open = false }) {
                names.forEach { (id, label) -> DropdownMenuItem(text = { Text(label) }, onClick = {
                    open = false
                    if (id != current && !saving) {
                        saving = true
                        scope.launch {
                            try {
                                if (!vm.flush()) return@launch
                                val saved = withContext(Dispatchers.IO) {
                                    dev.kento.core.text.I18n.choose(context, id)
                                }
                                if (saved) restartApp(context)
                                else vm.message.value = SettingsMessage(tr("Не удалось сохранить настройки"))
                            } finally { saving = false }
                        }
                    }
                }, trailingIcon = if (id == current) { { Symbol(Glyph.Check, color = Accent, size = 18.dp) } } else null) }
            }
        }
    }
}

/** Starts the app afresh, so strings built once at start (menus, lists) come up in the new language too. */
private fun restartApp(context: android.content.Context) {
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
    launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
    context.startActivity(launch)
    Runtime.getRuntime().exit(0)
}

/** "Message colour" row with a swatch; the menu previews each colour as a tiny bubble. */
@Composable
private fun BubblePicker(tone: BubbleTone, pick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().clickable { open = true }.heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Symbol(Glyph.Chat, color = Paper, size = 21.dp)
            Spacer(Modifier.width(15.dp))
            Text(tr("Цвет сообщений"), Modifier.weight(1f), color = Paper, fontSize = 16.sp)
            Box(Modifier.size(10.dp).clip(CircleShape).background(tone.swatch))
            Spacer(Modifier.width(8.dp))
            Text(tone.title, color = Muted, fontSize = 15.sp)
            Spacer(Modifier.width(8.dp))
            Symbol(Glyph.Down, color = Muted, size = 15.dp)
        }
        Box(Modifier.align(Alignment.TopEnd)) {
            SettingsMenu(open, { open = false }) {
                BubbleTone.entries.forEach { option ->
                    DropdownMenuItem(text = { Text(option.title) }, onClick = { open = false; pick(option.id) },
                        leadingIcon = { Box(Modifier.size(width = 26.dp, height = 18.dp).clip(RoundedCornerShape(9.dp)).background(option.fill),
                            contentAlignment = Alignment.Center) { Box(Modifier.size(6.dp).clip(CircleShape).background(option.swatch)) } },
                        trailingIcon = if (option == tone) { { Symbol(Glyph.Check, color = Accent, size = 18.dp) } } else null)
                }
            }
        }
    }
}

internal fun host(url: String) = url.trim().toHttpUrlOrNull()?.let { if (it.port == 443 || it.port == 80) it.host else it.host + ":" + it.port }
    ?: tr("Адрес не указан")

private enum class ModelSetting { Chat, Memory, Effort }

/** The API key field with a show/hide toggle; used by connections. */
@Composable
internal fun SecretField(label: String, value: String, change: (String) -> Unit, revealable: Boolean = true) {
    var visible by remember { mutableStateOf(false) }
    FieldCard(label, value, change, placeholder = tr("Не задан"), keyboard = KeyboardOptions(keyboardType = KeyboardType.Password),
        hidden = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailing = if (revealable) { {
            IconButton({ visible = !visible }) { Symbol(Glyph.Eye, if (visible) tr("Скрыть ключ") else tr("Показать ключ"), Muted) }
        } } else null)
}
