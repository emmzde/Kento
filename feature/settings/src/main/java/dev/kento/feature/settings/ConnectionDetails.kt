package dev.kento.feature.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.net.RequestHistory
import dev.kento.data.settings.*
import dev.kento.llm.Compatibility
import dev.kento.llm.ConnectionProxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun DirectoryUpdate(vm: SettingsEditor) {
    val scope = rememberCoroutineScope()
    var version by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var permission by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { version = KnowledgeBase.version() }
    SectionLabel(tr("Справочник моделей"))
    ChoiceGroup(Card) {
        NavigationRow(if (busy) tr("Обновляем…") else tr("Обновить базу моделей"),
            icon = Glyph.Refresh, subtitle = version) { if (!busy) permission = true }
    }
    if (failed) Hint(tr("Обновление не удалось. Сохранён прежний справочник."))
    if (permission) EditPanel(tr("Обновить базу моделей?"), { permission = false }, {
        permission = false
        busy = true
        scope.launch {
            try {
                KnowledgeBase.refresh()
                version = KnowledgeBase.version()
                vm.changeBook { b -> b.copy(profiles = b.profiles.map { it.copy(catalogAt = 0L) }) }
                failed = false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }, action = tr("Обновить")) {
        Text(tr("Справочники models.dev и LiteLLM загрузятся с models.dev и GitHub. Ключи и чаты не отправляются. Изменения применятся при следующей загрузке каталога."))
    }
}

@Composable
internal fun ConnectionDetails(book: ProfileBook, vm: SettingsEditor) {
    val account = book.active
    val prepared = ConnectionPresets.get(account.provider)
    val checking by vm.checking.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf<Settings?>(null) }
    var resetCount by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    SectionLabel(tr("Подключение") + " · " + account.displayName())
    val customized = prepared.compatibility != account.compatibility
    Fold(tr("Совместимость"), if (customized) tr("Вручную") else tr("Авто")) {
        val report = remember(account, resetCount, checking) {
            listOf(account.displayName() + " · " + host(account.baseUrl), account.model,
                tr("Протокол") + ": " + dev.kento.llm.Adapter(account.provider, account.compatibility).protocol,
                RequestHistory.learned(account), RequestHistory.stability(account.id, account.model))
                .filter { it.isNotBlank() }.joinToString("\n")
        }
        SelectionContainer { Text(book.redact(report), color = Muted) }
        CardAction(tr("Проверить подключение"), vm::check, enabled = !checking && !account.needsReview)
        TextButton({ context.shareReport(book, report) }) { Text(tr("Поделиться отчётом")) }
        if (account.model.isNotBlank() && account.configured) {
            val cost = vm.probeCost(account)
            if (cost == null) Hint(tr("Проба недоступна: цена неизвестна или оценка выше 0,05 USD."))
            else CardAction(tr("Проверить модель"), { confirming = account }, enabled = !checking)
        }
        confirming?.let { snapshot ->
            EditPanel(tr("Отправить тестовый запрос?"), { confirming = null }, {
                confirming = null
                vm.checkModel(snapshot)
            }, enabled = snapshot == account && !checking, action = tr("Проверить")) {
                Text(snapshot.model + " · " + host(snapshot.baseUrl))
                Text(tr("Проба отправит короткий тест без истории чата. Оценка: до {0} USD. Стоимость определяет провайдер.",
                    vm.probeCost(snapshot)?.toBigDecimal()?.toPlainString().orEmpty()))
            }
        }
        ManualCompatibility(book, vm)
        CardAction(tr("Сбросить к автоматике"), {
            RequestHistory.reset(account)
            vm.edit { it.copy(compatibility = prepared.compatibility, overrides = it.overrides - account.model) }
            resetCount++
        })
    }
    Fold(tr("Прокси"), account.proxy?.type?.uppercase() ?: tr("Выключен")) { ConnectionProxyEditor(account, vm) }
    if (account.model.isNotBlank()) {
        key(account.model) {
            Fold(tr("Возможности модели"), account.model) { ModelCapabilities(account, vm) }
            Fold(tr("Резервные модели"), account.reserve[account.model].orEmpty().size.toString()) {
                FallbackEditor(book, vm)
            }
        }
    }
    Fold(tr("Журнал запросов"), if (account.logRequests) tr("Включён") else tr("Выключен")) {
        var log by remember { mutableStateOf(RequestHistory.read(account.id)) }
        ChoiceGroup(Card) {
            SwitchRow(tr("Сохранять журнал"), account.logRequests, tr("Только на устройстве, без ключей")) { value ->
                vm.edit { it.copy(logRequests = value) }
            }
        }
        Text(RequestHistory.stability(account.id, account.model), color = Muted)
        if (log.isNotBlank()) {
            SelectionContainer { Text(book.redact(log.takeLast(6000)), color = Muted) }
            CardAction(tr("Поделиться"), { context.shareReport(book, log) })
            CardAction(tr("Очистить журнал"), { RequestHistory.clear(account.id); log = "" })
        } else Hint(tr("Журнал пуст"))
    }
}

@Composable
private fun ConnectionProxyEditor(account: Settings, vm: SettingsEditor) {
    val original = account.proxy ?: ConnectionProxy()
    var type by remember { mutableStateOf(original.type) }
    var address by remember { mutableStateOf(original.host) }
    var port by remember { mutableStateOf(original.port.toString()) }
    var name by remember { mutableStateOf(original.username) }
    var password by remember { mutableStateOf(original.password) }
    val candidate = ConnectionProxy(type, address.trim(), port.toIntOrNull() ?: 0, name, password)
    val valid = runCatching { candidate.validate() }.isSuccess
    ChoiceGroup(Card) {
        DropRow(tr("Тип прокси"), type, linkedMapOf("http" to "HTTP", "socks5" to "SOCKS5")) { type = it }
    }
    FieldCard(tr("Адрес сервера"), address, { address = it }, placeholder = "localhost")
    FieldCard(tr("Порт"), port, { if (it.length <= 5 && it.all(Char::isDigit)) port = it })
    SecretField(tr("Логин"), name, { name = it })
    SecretField(tr("Пароль"), password, { password = it })
    Hint(tr("Прокси действует только для этого подключения. Данные входа не экспортируются."))
    CardAction(tr("Применить прокси"), { vm.edit { it.copy(proxy = candidate) } }, valid && account.proxy != candidate)
    if (account.proxy != null) CardAction(tr("Отключить прокси"), {
        name = ""; password = ""; address = ""
        vm.edit { it.copy(proxy = null) }
    })
}

@Composable
private fun FallbackEditor(book: ProfileBook, vm: SettingsEditor) {
    val account = book.active
    val model = account.model
    val candidates = account.reserve[model].orEmpty()
    var open by remember { mutableStateOf(false) }
    fun update(list: List<ModelRef>) = vm.edit { s ->
        s.copy(reserve = if (list.isEmpty()) s.reserve - model else s.reserve + (model to list))
    }
    Hint(tr("Только если ответ ещё не начался. Резервный провайдер получит контекст чата, включая вложения и инструкции."))
    if (candidates.isNotEmpty()) ChoiceGroup(Card) {
        candidates.forEachIndexed { i, ref ->
            if (i > 0) ChoiceDivider()
            val target = book.profiles.find { it.id == ref.connectionId }
            NavigationRow(target?.displayName().orEmpty(), subtitle = ref.modelId, trailing = Glyph.Trash) {
                update(candidates - ref)
            }
        }
    }
    CardAction(tr("Добавить резервную модель"), { open = true })
    if (open) ModelTarget(book, tr("Резервная модель"), null, { open = false }, allowClear = false) { id, value ->
        val ref = ModelRef(id, value)
        if (ref != ModelRef(account.id, model) && ref !in candidates) update(candidates + ref)
    }
}

@Composable
private fun ModelCapabilities(s: Settings, vm: SettingsEditor) {
    val id = s.model
    val source = s.option() ?: ModelOption(id)
    val override = s.overrides[id]
    val fields = linkedMapOf(
        "context" to tr("Окно контекста"), "output" to tr("Максимум токенов ответа"),
        "priceIn" to tr("Вход"), "priceOut" to tr("Выход"), "priceCached" to tr("Чтение кэша"),
        "priceCacheWrite" to tr("Запись кэша"), "pricePerRequest" to tr("За один запрос, USD"))
    val values = remember(source) {
        mutableStateMapOf("context" to source.contextLength?.toString().orEmpty(), "output" to source.maxOutput?.toString().orEmpty(),
            "priceIn" to source.priceIn?.toString().orEmpty(), "priceOut" to source.priceOut?.toString().orEmpty(),
            "priceCached" to source.priceCached?.toString().orEmpty(), "priceCacheWrite" to source.priceCacheWrite?.toString().orEmpty(),
            "pricePerRequest" to source.pricePerRequest?.toString().orEmpty())
    }
    var tools by remember(source) { mutableStateOf(source.tools) }
    var photo by remember(source) { mutableStateOf(source.vision) }
    var pdf by remember(source) { mutableStateOf(source.pdf) }
    var efforts by remember(source) { mutableStateOf(source.efforts.joinToString(", ")) }
    val labels = linkedMapOf("" to tr("не подтверждено"), "true" to tr("Да"), "false" to tr("Нет"))
    fun provenance(key: String) = source.sources[key] ?: source.source.ifBlank { tr("не подтверждено") }
    Hint(tr("Источник") + ": " + provenance("id"))
    val identity by produceState<String?>(null, s.provider, id) { value = KnowledgeBase.identity(s) }
    identity?.let { Hint(it) }
    ChoiceGroup(Card) {
        DropRow(tr("Инструменты"), tools?.toString().orEmpty(), labels, provenance("tools")) { tools = it.toBooleanStrictOrNull() }
        ChoiceDivider()
        DropRow(tr("Зрение"), photo?.toString().orEmpty(), labels, provenance("vision")) { photo = it.toBooleanStrictOrNull() }
        ChoiceDivider()
        DropRow("PDF", pdf?.toString().orEmpty(), labels, provenance("pdf")) { pdf = it.toBooleanStrictOrNull() }
    }
    FieldCard(tr("Уровни рассуждений"), efforts, { efforts = it }, placeholder = "off, low, medium, high")
    for ((key, name) in fields) {
        if (key == "priceIn") SectionLabel(tr("Цена в USD за миллион токенов"))
        FieldCard(name, values[key].orEmpty(), { values[key] = it.replace(',', '.').take(24) })
        Hint(provenance(key))
    }
    val valid = values.all { (key, input) ->
        input.isBlank() || if (key.startsWith("price")) input.toDoubleOrNull()?.let { it.isFinite() && it in 0.0..1e9 } == true
            else input.toIntOrNull()?.let { it in 1..100_000_000 } == true
    }
    val levels = efforts.split(',').map { it.trim() }.filter(String::isNotBlank).distinct()
    CardAction(tr("Применить к модели"), {
        val edited = source.copy(contextLength = values["context"]?.toIntOrNull(), maxOutput = values["output"]?.toIntOrNull(),
            tools = tools, vision = photo, pdf = pdf, efforts = levels, priceIn = values["priceIn"]?.toDoubleOrNull(),
            priceOut = values["priceOut"]?.toDoubleOrNull(), priceCached = values["priceCached"]?.toDoubleOrNull(),
            priceCacheWrite = values["priceCacheWrite"]?.toDoubleOrNull(), pricePerRequest = values["pricePerRequest"]?.toDoubleOrNull(),
            source = tr("Вручную"), sources = emptyMap())
        vm.edit { it.copy(overrides = it.overrides + (id to edited), visionOverrides = it.visionOverrides - id) }
    }, valid && levels.size <= 20 && levels.all { it.length <= 40 && it.none(Char::isISOControl) })
    if (override != null) CardAction(tr("Сбросить возможности модели"), { vm.edit {
        it.copy(overrides = it.overrides - id, visionOverrides = it.visionOverrides - id)
    } })
}
