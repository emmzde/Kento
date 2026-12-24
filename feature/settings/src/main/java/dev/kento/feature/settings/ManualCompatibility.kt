package dev.kento.feature.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.settings.*
import dev.kento.data.net.RequestHistory
import dev.kento.llm.Compatibility

/** Only the profile is portable. Host, API key, proxy, and extra header values are account-local. */
@Composable
internal fun ManualCompatibility(book: ProfileBook, vm: SettingsEditor) {
    val account = book.active
    val profile = account.compatibility
    var editing by remember { mutableStateOf(false) }
    var json by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<Compatibility?>(null) }
    var issue by remember { mutableStateOf(false) }
    val custom = !ConnectionPresets.get(account.provider).native
    fun portable(p: Compatibility): String = p.toJson().also { raw ->
        require(book.secrets().none { it.length >= 6 && it in raw })
    }
    fun export(s: Settings) = portable(RequestHistory.portable(s.copy(allSecrets = book.secrets())))
    fun apply(value: Compatibility) {
        val checked = value.validate()
        checked.models.keys.forEach { checked.forModel(it) }
        vm.edit { it.copy(compatibility = checked) }
    }
    if (!custom) Hint(tr("Родной адаптер управляет протоколом и адресами. Для другого протокола создайте подключение «Свой адрес»."))
    ChoiceGroup(Card) {
        NavigationRow(tr("Ручная настройка"), icon = Glyph.Edit) { editing = true }
        ChoiceDivider()
        NavigationRow(tr("Править как JSON"), icon = Glyph.File) {
            runCatching { json = portable(profile) }.onFailure { issue = true }
        }
        if (book.profiles.size > 1) {
            ChoiceDivider()
            val others = book.profiles.filterNot { it.id == account.id }
            DropRow(tr("Скопировать профиль"), "", others.associate { it.id to it.displayName() }) { id ->
                runCatching {
                    pending = Compatibility.fromJson(export(others.first { it.id == id }))
                }.onFailure { issue = true }
            }
        }
    }
    if (issue) Hint(tr("Не удалось прочитать профиль. Проверьте поля и удалите секреты."))
    JsonFiles("kento-compatibility.json", { export(account) }) { raw -> pending = Compatibility.fromJson(raw) }
    if (editing) CompatibilityForm(profile, custom, { editing = false }) { value -> apply(value); editing = false }
    json?.let { value ->
        val parsed = remember(value) { runCatching { Compatibility.fromJson(value) }.getOrNull() }
        EditPanel(tr("Править как JSON"), { json = null }, {
            parsed?.let { apply(it.copy(headers = profile.headers)) }
            json = null
        }, parsed != null, action = tr("Применить")) {
            Hint(tr("Схема: protocol, chatPath, modelsPath, authHeader, reasoning, toolMode, stream, omit, rename, extra и models. Пути относительные. Дополнительные заголовки задаются отдельно."))
            FieldCard("JSON", value, { json = it }, singleLine = false, minLines = 8, maxLines = 18)
            if (parsed == null) Text(tr("Профиль не прошёл проверку"), color = Warning)
        }
    }
    pending?.let { candidate ->
        EditPanel(tr("Применить профиль?"), { pending = null }, {
            apply(candidate.copy(headers = profile.headers)); pending = null
        }, action = tr("Применить")) {
            Text(tr("Адрес и ключ не изменятся. Проверьте пути, поля и авторизацию до сохранения."))
            Text(candidate.toJson())
        }
    }
}

@Composable
private fun CompatibilityForm(original: Compatibility, custom: Boolean, close: () -> Unit, save: (Compatibility) -> Unit) {
    var draft by remember { mutableStateOf(original) }
    var timeout by remember { mutableStateOf(original.timeoutSeconds.toString()) }
    var imageLimit by remember { mutableStateOf(original.maxImages?.toString().orEmpty()) }
    var excluded by remember { mutableStateOf(original.omit.joinToString(", ")) }
    var header by remember { mutableStateOf("") }
    var value by remember { mutableStateOf("") }
    val parsed = runCatching {
        val prepared = if (header.isNotEmpty()) draft.copy(headers = draft.headers + (header.trim() to value)) else draft
        val checked = prepared.copy(timeoutSeconds = timeout.toInt(),
            maxImages = imageLimit.takeIf { it.isNotBlank() }?.toInt(),
            omit = excluded.split(',').map(String::trim).filter(String::isNotBlank).toSet()).validate()
        checked.models.keys.forEach { checked.forModel(it) }
        checked
    }.getOrNull()
    EditPanel(tr("Ручная настройка"), close, { parsed?.let(save) }, parsed != null) {
        if (custom) {
            ChoiceGroup(Card) {
                DropRow(tr("Протокол"), draft.protocol, linkedMapOf("auto" to tr("Авто"), "chat" to "Chat Completions",
                    "responses" to "Responses", "anthropic" to "Anthropic", "gemini" to "Gemini", "ollama" to "Ollama"))
                    { draft = draft.copy(protocol = it) }
                ChoiceDivider()
                DropRow(tr("Шлюз"), draft.engine, linkedMapOf("" to tr("Авто"), "oneapi" to "One API",
                    "newapi" to "New API", "litellm" to "LiteLLM")) { draft = draft.copy(engine = it) }
                ChoiceDivider()
                DropRow(tr("Рассуждения"), draft.reasoning, listOf("auto", "effort", "thinking", "enable_thinking",
                    "reasoning", "template", "think", "none", "always", "budget").associateWith { it }) { draft = draft.copy(reasoning = it) }
                ChoiceDivider()
                DropRow(tr("Инструменты"), draft.toolMode, linkedMapOf("native" to tr("Родной формат"),
                    "text" to tr("Текстом"), "off" to tr("Выключены"))) { draft = draft.copy(toolMode = it) }
                ChoiceDivider()
                DropRow(tr("Роль инструкций"), draft.systemRole, listOf("system", "user", "developer").associateWith { it })
                    { draft = draft.copy(systemRole = it) }
                ChoiceDivider()
                DropRow(tr("Повтор рассуждений"), draft.replay, listOf("auto", "never", "tools", "always", "signed").associateWith { it })
                    { draft = draft.copy(replay = it) }
                ChoiceDivider()
                SwitchRow(tr("Ответ потоком"), draft.stream) { draft = draft.copy(stream = it) }
                ChoiceDivider()
                SwitchRow(tr("Автонастройка по ответам сервера"), draft.autoTune) { draft = draft.copy(autoTune = it) }
                ChoiceDivider()
                SwitchRow(tr("Объединять соседние роли"), draft.mergeRoles) { draft = draft.copy(mergeRoles = it) }
            }
            FieldCard(tr("Путь чата"), draft.chatPath, { draft = draft.copy(chatPath = it) }, placeholder = "chat/completions")
            FieldCard(tr("Путь каталога"), draft.modelsPath, { draft = draft.copy(modelsPath = it) }, placeholder = "models")
            FieldCard(tr("Путь баланса"), draft.balancePath, { draft = draft.copy(balancePath = it) })
            FieldCard(tr("Единица баланса"), draft.currency, { draft = draft.copy(currency = it) })
            FieldCard(tr("Заголовок авторизации"), draft.authHeader, { draft = draft.copy(authHeader = it) }, placeholder = "Authorization")
            FieldCard(tr("Префикс ключа"), draft.authPrefix.orEmpty(), { draft = draft.copy(authPrefix = it) }, placeholder = "Bearer ")
            FieldCard(tr("Поле лимита ответа"), draft.outputField, { draft = draft.copy(outputField = it) }, placeholder = "max_tokens")
            FieldCard(tr("Исключить поля"), excluded, { excluded = it }, placeholder = "top_p, temperature")
            FieldCard(tr("Лимит изображений"), imageLimit, { imageLimit = it })
        }
        FieldCard(tr("Ожидание ответа, сек."), timeout, { timeout = it })
        SectionLabel(tr("Дополнительные заголовки"))
        Hint(tr("Значения не переносятся с профилем. Ключ задаётся отдельно в подключении."))
        draft.headers.keys.forEach { key ->
            TextButton({ draft = draft.copy(headers = draft.headers - key) }) { Text(tr("Удалить") + " · " + key) }
        }
        FieldCard(tr("Имя заголовка"), header, { header = it })
        SecretField(tr("Значение заголовка"), value, { value = it })
        if (parsed == null) Text(tr("Профиль не прошёл проверку"), color = Warning)
    }
}
