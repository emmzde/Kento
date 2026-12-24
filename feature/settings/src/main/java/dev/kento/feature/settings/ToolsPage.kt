package dev.kento.feature.settings

import android.app.Activity
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.settings.ProfileBook
import dev.kento.data.tools.*
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicReference

@Composable
internal fun ToolsPage(book: ProfileBook, vm: SettingsEditor) {
    val config = book.tools
    var manager by remember { mutableStateOf("") }
    var server by remember { mutableStateOf<McpServer?>(null) }
    fun change(edit: (ToolSettings) -> ToolSettings) {
        vm.changeBook { it.copy(tools = edit(it.tools)) }
    }
    SectionLabel(tr("Расширения"))
    ChoiceGroup(Card) {
        NavigationRow(tr("Серверы MCP"), config.servers.size.toString(), Glyph.Plug) { manager = "mcp" }
        ChoiceDivider()
        NavigationRow(tr("Навыки"), config.skills.size.toString(), Glyph.Book) { manager = "skills" }
    }
    SectionLabel(tr("Разрешения"))
    Hint(tr("Внешние действия после чтения веб-страниц, вложений, навыков или ответов MCP всегда требуют подтверждения."))
    ChoiceGroup(Card) {
        config.choices().forEachIndexed { i, choice ->
            if (i != 0) ChoiceDivider()
            key(choice.name) {
                PermissionRow(choice, config.permission(choice.name, choice.write)) { level ->
                    change { it.copy(permissions = it.permissions + (choice.name to level)) }
                }
            }
        }
    }
    when (manager) {
        "skills" -> SkillLibrary(book, vm) { manager = "" }
        "mcp" -> {
            val editing = server
            if (editing != null) ServerEditor(editing, cancel = { server = null }, save = { saved ->
                change { current -> current.saveServer(saved) }
                server = null
            }) else ToolSheet(tr("Серверы MCP"), { manager = "" }) {
                Hint(tr("Вы сами выбираете серверы и инструменты. Сервер получит аргументы каждого разрешённого вызова."))
                config.servers.forEach { entry ->
                    key(entry.id) {
                        var deleting by remember { mutableStateOf(false) }
                        ChoiceGroup(Card) {
                            SwitchRow(entry.label, entry.enabled, entry.url) { on ->
                                change { old -> old.copy(servers = old.servers.map { if (it.id == entry.id) it.copy(enabled = on) else it }) }
                            }
                            ChoiceDivider()
                            NavigationRow(tr("Подключение и инструменты"), entry.tools.count { it.enabled }.toString()) { server = entry }
                            ChoiceDivider()
                            NavigationRow(tr("Удалить сервер"), tint = Warning, trailing = null) { deleting = true }
                        }
                        if (deleting) RemoveToolDialog(entry.label, { deleting = false }) {
                            change { old -> old.copy(servers = old.servers.filterNot { it.id == entry.id },
                                permissions = old.permissions - entry.tools.map { entry.qualified(it) }.toSet()) }
                        }
                    }
                }
                CardAction(tr("Добавить сервер"), { server = McpServer(url = "", label = "") })
            }
        }
    }
}

@Composable
private fun PermissionRow(choice: ToolChoice, permission: ToolPermission, change: (ToolPermission) -> Unit) {
    val labels = mapOf(ToolPermission.Allow to tr("Разрешено"), ToolPermission.Ask to tr("Спрашивать"),
        ToolPermission.Deny to tr("Запрещено"))
    var menu by remember { mutableStateOf(false) }
    Box {
        NavigationRow(choice.title, labels.getValue(permission), trailing = Glyph.Down,
            subtitle = if (choice.write) tr("Внешнее действие") else tr("Только чтение")) { menu = true }
        SettingsMenu(menu, { menu = false }) {
            labels.forEach { (item, name) -> DropdownMenuItem({ Text(name) }, { menu = false; change(item) }) }
        }
    }
}

@Composable
internal fun AssistantTools(config: ToolSettings, skillIds: Set<String>, disabledTools: Set<String>,
    change: (Set<String>, Set<String>) -> Unit) {
    SectionLabel(tr("Инструменты"))
    ChoiceGroup(Card) {
        config.choices().forEachIndexed { i, choice ->
            if (i > 0) ChoiceDivider()
            val permitted = config.permission(choice.name, choice.write) != ToolPermission.Deny
            SwitchRow(choice.title, choice.name !in disabledTools && permitted,
                if (permitted) "" else tr("Запрещено в настройках"), enabled = permitted) { enabled ->
                change(skillIds, if (enabled) disabledTools - choice.name else disabledTools + choice.name)
            }
        }
    }
    if (config.skills.isNotEmpty()) {
        SectionLabel(tr("Навыки"))
        ChoiceGroup(Card) {
            config.skills.forEachIndexed { i, skill ->
                if (i > 0) ChoiceDivider()
                SwitchRow(skill.name, skill.name in skillIds, skill.description) { on ->
                    change(if (on) skillIds + skill.name else skillIds - skill.name, disabledTools)
                }
            }
        }
    }
}

@Composable
private fun RemoveToolDialog(name: String, cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, containerColor = Panel, title = { Text(tr("Удалить «{0}»?", name)) },
        dismissButton = { TextButton(onClick = cancel) { Text(tr("Отмена")) } },
        confirmButton = { TextButton(onClick = { confirm(); cancel() }) { Text(tr("Удалить"), color = Warning) } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolSheet(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = sheetColor,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, color = Paper, fontSize = 20.sp)
            content()
        }
    }
}

@Composable
private fun SkillLibrary(book: ProfileBook, vm: SettingsEditor, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<AgentSkill?>(null) }
    var text by remember { mutableStateOf("") }
    var github by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    fun load(work: suspend () -> AgentSkill) {
        if (busy) return
        issue = ""
        busy = true
        scope.launch {
            try { preview = withContext(Dispatchers.IO) { work() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue = tr("Проверьте SKILL.md, размер файлов и доступ к папке.") }
            finally { busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) load { requireNotNull(context.contentResolver.openInputStream(uri)).use(SkillImport::read) }
    }
    val skill = preview
    if (skill != null) {
        val existing = book.tools.skills.find { it.name == skill.name }
        val fits = skill.sizeBytes() + book.tools.skills.filterNot { it.name == skill.name }.sumOf { it.sizeBytes() } <= SkillImport.MAX_LIBRARY
        ToolSheet(skill.name, { preview = null }) {
            Hint(skill.description)
            Hint(tr("Скрипты не запускаются. Модели доступны только инструкции и текстовые файлы."))
            SelectionContainer { Text(skill.instructions, color = Paper, fontSize = 14.sp) }
            skill.files.forEach { (name, content) ->
                var open by remember(name) { mutableStateOf(false) }
                ChoiceGroup(Card) { NavigationRow(name, trailing = if (open) Glyph.Up else Glyph.Down) { open = !open } }
                if (open) SelectionContainer { Text(content, color = Paper, fontSize = 14.sp) }
            }
            if (skill.skipped.isNotEmpty()) Hint(tr("Не загружены: {0}", skill.skipped.joinToString()))
            if (!fits) Notice(tr("Лимит библиотеки навыков: 1 МБ"))
            if (existing != null && existing != skill) Hint(tr("Замена изменит инструкции во всех ассистентах с этим навыком."))
            if (existing != skill) CardAction(if (existing == null) tr("Добавить в библиотеку") else tr("Заменить навык"), {
                vm.changeBook { current ->
                    current.copy(tools = current.tools.copy(skills = current.tools.skills.filterNot { it.name == skill.name } + skill))
                }
                text = ""
                github = ""
                preview = null
            }, enabled = fits)
            CardAction(tr("Назад"), { preview = null })
        }
        return
    }
    ToolSheet(tr("Навыки"), dismiss) {
        Hint(tr("Перед включением проверьте инструкции и файлы. Выберите навыки отдельно для каждого ассистента."))
        for (saved in book.tools.skills) key(saved.name) {
            var deleting by remember { mutableStateOf(false) }
            ChoiceGroup(Card) {
                NavigationRow(saved.name, subtitle = saved.description) { preview = saved }
                ChoiceDivider()
                SwitchRow(tr("Включить для Kento"), saved.name in book.active.skillIds) { enabled ->
                    vm.changeBook { current ->
                        val ids = current.active.skillIds
                        current.replace(current.active.copy(skillIds = if (enabled) ids + saved.name else ids - saved.name))
                    }
                }
                ChoiceDivider()
                NavigationRow(tr("Удалить навык"), trailing = null, tint = Warning) { deleting = true }
            }
            if (deleting) RemoveToolDialog(saved.name, { deleting = false }) {
                vm.changeBook { current ->
                    current.copy(tools = current.tools.copy(skills = current.tools.skills.filterNot { it.name == saved.name }),
                        profiles = current.profiles.map { it.copy(skillIds = it.skillIds - saved.name) },
                        assistants = current.assistants.map { it.copy(skillIds = it.skillIds - saved.name) })
                }
            }
        }
        SectionLabel(tr("Импорт навыка"))
        if (issue.isNotBlank()) Notice(issue)
        if (busy) Notice(tr("Читаю навык…"), tone = Tone.Info)
        CardAction(tr("Открыть .md или .zip"), {
            try { picker.launch(arrayOf("*/*")) } catch (_: RuntimeException) { issue = tr("Не удалось открыть файл") }
        }, enabled = !busy)
        FieldCard(tr("Текст SKILL.md"), text, { text = it.take(SkillImport.MAX_MARKDOWN + 1) }, singleLine = false, minLines = 3)
        CardAction(tr("Посмотреть содержимое"), { val input = text; load { SkillImport.parse(input) } }, enabled = !busy && text.isNotBlank())
        FieldCard(tr("Папка GitHub"), github, { github = it.take(2048) }, placeholder = "https://github.com/owner/repo/tree/main/skill")
        CardAction(tr("Загрузить для просмотра"), { val link = github; load { SkillImport.github(link) } },
            enabled = !busy && github.isNotBlank())
    }
}

/** No token is placed in an Intent, persisted in UI state, or written to logs. */
private object BrowserReturn {
    val pending = AtomicReference<CompletableDeferred<String>?>(null)
}

class McpCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val data = intent?.data
        if (data?.scheme == "$packageName.oauth" && data.host == "kento" && data.path == "/mcp") {
            BrowserReturn.pending.get()?.complete(data.toString())
        }
        finish()
    }
}

@Composable
private fun ServerEditor(initial: McpServer, cancel: () -> Unit, save: (McpServer) -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var entry by remember(initial.id) { mutableStateOf(initial) }
    var working by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    var issuer by remember { mutableStateOf("") }
    var client by remember { mutableStateOf("") }
    var scopes by remember { mutableStateOf("") }
    var auth by remember { mutableStateOf(false) }
    var headerName by remember { mutableStateOf("Authorization") }
    var headerValue by remember { mutableStateOf("") }
    val redirect = context.packageName + ".oauth://kento/mcp"

    fun perform(work: suspend (McpServer) -> McpServer) {
        if (working) return
        val before = entry
        working = true
        issue = ""
        scope.launch {
            try {
                before.validate()
                val result = work(before)
                if (entry == before) entry = result
            } catch (_: TimeoutCancellationException) { issue = tr("Время авторизации истекло") }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue = tr("Не удалось подключиться. Проверьте адрес, авторизацию и поддержку Streamable HTTP.") }
            finally { working = false }
        }
    }
    ToolSheet(tr("Сервер MCP"), cancel) {
        FieldCard(tr("Название"), entry.label, { entry = entry.copy(label = it.take(80)) })
        FieldCard(tr("Адрес сервера"), entry.url, { value ->
            if (value != entry.url) {
                entry = entry.copy(url = value.trim().take(2048), headers = emptyMap(), tools = emptyList(), oauth = null, enabled = false)
                headerValue = ""
            }
        }, placeholder = "https://example.org/mcp")
        Hint(tr("При смене адреса учётные данные сбрасываются. Инструменты выключены, пока вы их не выберете."))
        if (issue.isNotBlank()) Notice(issue)
        if (working) Notice(tr("Подключаюсь…"), tone = Tone.Info)
        if (entry.oauth == null) {
            SectionLabel(tr("Заголовки авторизации"))
            for (key in entry.headers.keys) {
                ChoiceGroup(Card) {
                    NavigationRow(key, tr("Удалить"), trailing = Glyph.Trash) { entry = entry.withAuthorization(headers = entry.headers - key) }
                }
            }
            FieldCard(tr("Имя заголовка"), headerName, { headerName = it.take(80) })
            SecretField(tr("Значение заголовка"), headerValue, { headerValue = it.take(8192) }, revealable = false)
            Hint(tr("Для Authorization укажите Bearer и токен через пробел."))
            CardAction(tr("Добавить заголовок"), {
                val next = entry.withAuthorization(headers = entry.headers + (headerName.trim() to headerValue.trim()))
                if (runCatching { next.validate() }.isSuccess) {
                    entry = next
                    headerValue = ""
                    issue = ""
                } else issue = tr("Проверьте название сервера, адрес и заголовок")
            }, enabled = !working && headerName.isNotBlank() && headerValue.isNotBlank())
        }
        if (entry.oauth != null) {
            CardAction(tr("Забыть авторизацию OAuth"), { entry = entry.withAuthorization(oauth = null) })
        } else if (entry.headers.keys.none { it.equals("Authorization", true) }) {
            ChoiceGroup(Card) { SwitchRow("OAuth 2.1 · PKCE", auth) { auth = it } }
            if (auth) {
                Hint(tr("Для зарегистрированного публичного клиента. Укажите этот адрес возврата:"))
                SelectionContainer { Text(redirect, color = Paper) }
                FieldCard(tr("Сервер авторизации"), issuer, { issuer = it.trim() }, placeholder = "https://example.org")
                FieldCard("Client ID", client, { client = it.trim() })
                FieldCard(tr("Области доступа"), scopes, { scopes = it })
                CardAction(tr("Войти через браузер"), {
                    perform { current ->
                        val challenge = McpOAuth.begin(current.url, issuer, client, redirect, scopes)
                        val result = CompletableDeferred<String>()
                        check(BrowserReturn.pending.compareAndSet(null, result))
                        try {
                            CustomTabsIntent.Builder().build().launchUrl(context, challenge.authorization.toUri())
                            val callback = withTimeout(300_000) { result.await() }
                            current.withAuthorization(oauth = challenge.exchange(callback))
                        } finally {
                            BrowserReturn.pending.compareAndSet(result, null)
                            result.cancel()
                        }
                    }
                }, enabled = !working && issuer.isNotBlank() && client.isNotBlank())
            }
        }
        CardAction(tr("Проверить и получить инструменты"), {
            perform { current ->
                val specs = McpClient(current).listTools()
                current.copy(tools = specs.map { spec ->
                    spec.copy(enabled = current.tools.any { it.enabled && it.copy(enabled = false) == spec })
                })
            }
        }, enabled = !working && headerValue.isBlank())
        if (entry.tools.isNotEmpty()) {
            SectionLabel(tr("Инструменты сервера"))
            ChoiceGroup(Card) {
                SwitchRow(tr("Сервер включён"), entry.enabled) { entry = entry.copy(enabled = it) }
                entry.tools.forEach { spec ->
                    ChoiceDivider()
                    SwitchRow(spec.name, spec.enabled, listOf(
                        if (spec.readOnly) tr("Только чтение") else tr("Внешнее действие"), spec.description
                    ).filter(String::isNotBlank).joinToString(" · ")) { on ->
                        entry = entry.copy(tools = entry.tools.map { if (it.name == spec.name) it.copy(enabled = on) else it })
                    }
                }
            }
        }
        CardAction(tr("Сохранить сервер"), {
            if (runCatching { entry.validate() }.isSuccess) save(entry)
            else issue = tr("Проверьте название сервера, адрес и заголовок")
        }, enabled = !working && headerValue.isBlank() && entry.label.isNotBlank() && entry.url.isNotBlank())
        CardAction(tr("Отмена"), cancel)
    }
}
