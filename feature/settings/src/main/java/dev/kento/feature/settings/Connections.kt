package dev.kento.feature.settings

import dev.kento.core.text.tr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.ui.*
import dev.kento.data.settings.*

private val MenuShape = RoundedCornerShape(18.dp)

/** Drop-down menus of the settings screens share the raised card look. */
@Composable
internal fun SettingsMenu(expanded: Boolean, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    DropdownMenu(expanded, dismiss, shape = MenuShape, containerColor = menuColor, content = content)

/** The active account owns both the key and its origin. Local endpoints can work without a key. */
@Composable
internal fun Connections(book: ProfileBook, vm: SettingsEditor) {
    val checking by vm.checking.collectAsStateWithLifecycle()
    val report by vm.message.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val active = book.active
    val preset = ConnectionPresets.get(active.provider)
    var add by remember { mutableStateOf(false) }
    var remove by remember(active.id) { mutableStateOf(false) }
    SectionLabel(tr("Подключения"))
    ChoiceGroup(Card) {
        book.profiles.forEachIndexed { index, account ->
            if (index > 0) ChoiceDivider()
            NavigationRow(account.displayName(), icon = Glyph.Plug, subtitle = host(account.baseUrl),
                trailing = if (account.id == active.id) Glyph.Check else Glyph.Right) { vm.switchTo(account.id) }
        }
        ChoiceDivider()
        NavigationRow(tr("Добавить подключение"), icon = Glyph.Plus, tint = Accent) { add = true }
    }
    if (add) AddConnection({ add = false }) { vm.addAccount(it); add = false }
    key(active.id) {
        SectionLabel(preset.name)
        FieldCard(tr("Название подключения"), active.name, { v -> vm.edit { it.copy(name = v.take(100)) } },
            placeholder = preset.name)
        if (preset.local || preset.id == "custom" || active.baseUrl != preset.base) {
            FieldCard("Base URL", active.baseUrl, { v -> vm.edit { it.copy(baseUrl = v.trim()) } })
            Hint(tr("При смене адреса ключ и дополнительные заголовки очищаются. HTTP разрешён только в локальной сети."))
        }
        if (active.needsReview) {
            Hint(tr("Восстановлено из копии. До подтверждения запросы на этот адрес запрещены.") + " " + active.baseUrl)
            active.proxy?.let { proxy ->
                Hint(tr("Прокси") + ": " + proxy.type.uppercase() + " " + proxy.host + ":" + proxy.port + ". " +
                    tr("Логин и пароль прокси не восстановлены."))
            }
            active.reserve.values.flatten().distinct().forEach { ref ->
                val target = book.profiles.find { it.id == ref.connectionId }
                if (target != null) Hint(tr("Резервная модель") + ": " + ref.modelId + " · " + host(target.baseUrl))
            }
            CardAction(tr("Подтвердить адрес"), { vm.edit { it.copy(needsReview = false) } },
                dev.kento.data.net.validBase(active.baseUrl) && runCatching { active.proxy?.validate() }.isSuccess)
        }
        SecretField(tr("API-ключ"), active.apiKey, { v -> vm.edit { it.copy(apiKey = v) } })
        if (active.provider == "refuseless") Hint(tr("Ключ Refuseless начинается с abl_ и хранится в зашифрованном виде."))
        else if (preset.local) Hint(tr("Для локального сервера без авторизации оставьте ключ пустым."))
        if (preset.website.isNotEmpty() || active.apiKey.isNotEmpty()) ChoiceGroup(Card) {
            if (preset.website.isNotEmpty()) NavigationRow(if (preset.local) tr("Документация") else tr("Получить ключ"),
                icon = Glyph.Globe, subtitle = host(preset.website)) { context.openKentoLink(preset.website) }
            if (active.apiKey.isNotEmpty()) {
                if (preset.website.isNotEmpty()) ChoiceDivider()
                NavigationRow(tr("Удалить ключ"), icon = Glyph.Trash, tint = Warning) { vm.edit { it.copy(apiKey = "") } }
            }
        }
        CardAction(if (checking) tr("Проверяем…") else tr("Проверить подключение"), vm::check, enabled = !checking && !active.needsReview)
        report?.let { message ->
            TextButton({ context.shareReport(book, active.provider + " · " + host(active.baseUrl) + "\n" + message.text) }) {
                Text(tr("Поделиться отчётом"))
            }
        }
        if (active.catalogLoaded || active.model.isNotBlank() || preset.id == "custom" || preset.local) {
            var choosing by remember { mutableStateOf(false) }
            ChoiceGroup(Card) {
                NavigationRow(tr("Основная модель"), active.model.ifEmpty { tr("Выбрать") }) { choosing = true }
            }
            if (choosing) ModelTarget(book, tr("Основная модель"), ModelRef(active.id, active.model), { choosing = false }) {
                id, model -> vm.role("chat", id, model)
            }
        }
    }

    if (active.model.isNotBlank()) {
        SectionLabel(tr("Ответы"))
        ChoiceGroup(Card) {
            var open by remember { mutableStateOf(false) }
            val override = active.visionOverrides[active.model]
            val detected = when (active.option()?.vision) { true -> tr("зрение"); false -> "OCR"; null -> tr("каталог не загружен") }
            Box {
                NavigationRow(tr("Изображения"), when (override) { true -> tr("Зрение"); false -> tr("Локальный OCR"); null -> tr("Авто · {0}", detected) },
                    subtitle = active.model, trailing = Glyph.Down) { open = true }
                SettingsMenu(open, { open = false }) {
                    listOf(null to tr("Авто"), true to tr("Зрение"), false to tr("Локальный OCR")).forEach { (mode, label) ->
                        DropdownMenuItem({ Text(label) }, {
                            open = false
                            vm.edit { it.copy(visionOverrides = if (mode == null) it.visionOverrides - it.model else it.visionOverrides + (it.model to mode)) }
                        })
                    }
                }
            }
        }
        Hint(tr("«Изображения» решает, как модель получит фото: сама посмотрит на него или прочитает распознанный текст."))
    }
    TextButton({ remove = true }) { Text(tr("Удалить подключение"), color = Warning) }
    if (remove) EditPanel(tr("Удалить подключение?"), { remove = false }, { vm.remove(active.id); remove = false },
        action = tr("Удалить")) {
        Text(active.displayName())
        Text(tr("Чаты останутся на телефоне. Для продолжения выберите другое подключение."))
    }
}

@Composable
private fun AddConnection(close: () -> Unit, pick: (ConnectionPreset) -> Unit) {
    var query by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = close, containerColor = Panel, title = { Text(tr("Добавить подключение")) },
        confirmButton = { TextButton(close) { Text(tr("Отмена")) } },
        text = {
            Column {
                FieldCard(tr("Найти провайдера"), query, { query = it })
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for ((group, accounts) in listOf(tr("Популярные") to ConnectionPresets.popular,
                        tr("Другие") to ConnectionPresets.others, tr("Свой адрес") to listOf(ConnectionPresets.custom))) {
                        val filtered = accounts.filter { it.name.contains(query.trim(), true) || it.id == "custom" ||
                            it.base.contains(query.trim(), true) }
                        if (filtered.isNotEmpty()) {
                            SectionLabel(group)
                            ChoiceGroup(Card) {
                                filtered.forEachIndexed { index, entry ->
                                    if (index != 0) ChoiceDivider()
                                    NavigationRow(if (entry.id == "custom") tr("Свой адрес") else entry.name,
                                        subtitle = if (entry.id == "custom") tr("Совместимый сервер или шлюз") else host(entry.base))
                                        { pick(entry) }
                                }
                            }
                        }
                    }
                }
            }
        })
}
