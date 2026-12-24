package dev.kento.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.db.Message
import dev.kento.data.net.Usage
import dev.kento.data.net.chatEligible
import dev.kento.data.settings.ModelOption
import dev.kento.data.settings.ModelRef
import dev.kento.data.settings.ConnectionPresets
import dev.kento.data.settings.Settings
import dev.kento.data.settings.modelDetails
import java.util.Locale

internal fun Message.occupancy(): Int? {
    val prompt = promptTokens.takeIf { it > 0 } ?: promptEstimate.takeIf { it > 0 } ?: return null
    return if (contextWindow <= 0) null else (prompt.toLong() * 100 / contextWindow).coerceAtMost(100).toInt()
}

private data class ContextLevel(val percent: Int, val approximate: Boolean) {
    val label get() = (if (approximate) "≈ " else "") + percent + "%"
}

/** Newest first. Titles, summaries and other deferred work must not affect the speed of a finished reply. */
@Composable
private fun replyRounds(vm: ChatViewModel?, row: Message?): List<Usage> {
    if (vm == null || row == null) return emptyList()
    return key(vm, row.id) {
        val rounds by remember { vm.replyRounds(row) }.collectAsStateWithLifecycle(initialValue = emptyList())
        remember(rounds) { rounds.map { Usage.decode(it) } }
    }
}

/** The first round calibrates future prompts; the last round includes any tool results actually sent. */
private fun contextLevel(row: Message?, round: Usage?): ContextLevel? {
    if (row == null || row.contextWindow <= 0) return null
    return if (round != null && round.input > 0) ContextLevel(
        (round.input.coerceAtMost(row.contextWindow.toLong()) * 100 / row.contextWindow).toInt(), round.guessed > 0)
    else row.occupancy()?.let { ContextLevel(it, row.promptTokens == 0) }
}

@Composable
internal fun ChatNotices(vm: ChatViewModel, rows: List<Message>, routes: ChatRoutes) {
    val book by vm.book.collectAsStateWithLifecycle()
    val warning by vm.spendingWarning.collectAsStateWithLifecycle()
    val approval by vm.budgetQuestion.collectAsStateWithLifecycle()
    val context = rows.firstOrNull { it.role == "assistant" && it.state == "done" && !it.imageGeneration }
    val level = contextLevel(context, replyRounds(vm, context).firstOrNull())
    var details by remember(context?.id) { mutableStateOf(false) }
    if (details && context != null) ReplyDetails(vm, context) { details = false }
    val needsConnection = book?.profiles?.none { it.configured } == true && rows.isEmpty()
    val hint = when {
        needsConnection -> tr("Подключите провайдера")
        warning != null -> warning
        level != null && level.percent >= 80 -> tr("Контекст заполнен на {0}", level.label)
        else -> null
    }
    if (hint != null) Notice(hint, Modifier.fillMaxWidth().clickable {
        when {
            needsConnection -> routes.connection()
            warning != null -> routes.spending()
            context != null -> details = true
            else -> Unit
        }
    }
        .padding(horizontal = 16.dp, vertical = 6.dp), pulse = false)
    approval?.let { request ->
        val decline = { request.answer.complete(false); Unit }
        AlertDialog(onDismissRequest = decline, containerColor = Panel, shape = RoundedCornerShape(28.dp),
            title = { Text(tr("Лимит расходов")) },
            text = { Text(request.status.reason()) },
            confirmButton = { TextButton({ request.answer.complete(true) }) { Text(tr("Отправить всё равно")) } },
            dismissButton = { TextButton(decline) { Text(tr("Отмена")) } })
    }
}

/** Only shown for actual forks; the ordinary two-message conversation does not acquire an extra toolbar. */
@Composable
internal fun BranchControls(vm: ChatViewModel, message: Message, options: List<Long>, enabled: Boolean) {
    val index = options.indexOf(message.id)
    if (index < 0 || options.size < 2) return
    var confirm by remember(message.id) { mutableStateOf(false) }
    val previous = (index + options.lastIndex) % options.size
    val next = (index + 1) % options.size
    // Glyph.Right is a fixed canvas path. Keep the same labeled 48 dp tool buttons in both directions.
    val forward = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (message.role == "user") Spacer(Modifier.weight(1f))
        Box(Modifier.scale(-forward, 1f)) {
            ToolButton(Glyph.Right, tr("Предыдущая ветка"), { vm.chooseBranch(options[previous]) }, enabled = enabled, size = 16.dp)
        }
        Text(tr("{0} из {1}", index + 1, options.size), color = Muted, fontSize = 13.sp)
        Box(Modifier.scale(forward, 1f)) {
            ToolButton(Glyph.Right, tr("Следующая ветка"), { vm.chooseBranch(options[next]) }, enabled = enabled, size = 16.dp)
        }
        ToolButton(Glyph.Trash, tr("Удалить ветку"), { confirm = true }, enabled = enabled, size = 15.dp)
        if (message.role == "assistant") {
            val spend = remember(message.usage) { Usage.decode(message.usage) }
            Text(listOf(message.model, spend.shownCost()).filter(String::isNotBlank).joinToString(" · "),
                Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, color = Muted, fontSize = 12.sp)
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, containerColor = Panel,
        title = { Text(tr("Удалить эту ветку?")) },
        text = { Text(tr("Исчезнут это сообщение, его продолжения и их вложения. Другие ветки сохранятся.")) },
        confirmButton = { TextButton({ confirm = false; vm.chooseBranch(message.id, delete = true) }) {
            Text(tr("Удалить"), color = Warning)
        } },
        dismissButton = { TextButton({ confirm = false }) { Text(tr("Отмена")) } })
}

internal fun Usage.shownCost(): String = when {
    requests == 0 -> ""
    unpriced == requests -> tr("Цена неизвестна")
    else -> listOfNotNull(money(charged).takeIf { exact > 0 },
        ("≈ " + money(estimated)).takeIf { requests > exact + unpriced },
        tr("часть без цены").takeIf { unpriced > 0 }).joinToString(" + ")
}

private fun Settings.accountLabel(): String {
    val brand = ConnectionPresets.get(provider).name
    return if (name.isBlank() || name.equals(brand, true)) brand else "$name · $brand"
}

private data class PickerGroup(val account: Settings, val options: List<ModelOption>, val details: Map<String, String>)

/** Index once per account rather than walking a large catalogue for each character in the search box. */
internal fun Settings.chatOptions(): List<ModelOption> {
    val options = catalog.associateBy { it.id } + overrides
    return (modelIds() + overrides.keys).distinct().map { options[it] ?: ModelOption(it) }
        .filter { it.available && it.chatEligible() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatModelList(vm: ChatViewModel, question: Message?, dismiss: () -> Unit) {
    val accounts by vm.book.collectAsStateWithLifecycle()
    val current by vm.settings.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var selected by remember(question?.id) { mutableStateOf(listOf<ModelRef>()) }
    val comparing = question != null
    val catalogue = remember(accounts) {
        accounts?.profiles.orEmpty().filter { it.configured }.map { account ->
            val options = account.chatOptions()
            PickerGroup(account, options, account.copy(catalog = options).modelDetails())
        }
    }
    val groups = remember(catalogue, query) {
        val needle = query.trim()
        catalogue.mapNotNull { group ->
            val matchAll = group.account.accountLabel().contains(needle, true)
            val filtered = if (matchAll) group.options else group.options.filter {
                it.id.contains(needle, true) || it.name.contains(needle, true)
            }
            if (filtered.isEmpty()) null else group.copy(options = filtered)
        }
    }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = sheetColor,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (comparing) tr("Сравнить ответы") else tr("Выбор модели"), color = Paper, fontSize = 19.sp)
            SearchField(query, { query = it }, tr("Найти модель"))
            if (comparing) Hint(tr("Выберите 2–3 модели. Запрос и вложения получит каждая из них."))
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (groups.isEmpty()) item { Hint(tr("Нет доступных моделей")) }
                groups.forEach { (account, options, details) ->
                    item { SectionLabel(account.accountLabel()) }
                    items(options) { option ->
                        val id = option.id
                        val ref = ModelRef(account.id, id)
                        val checked = if (comparing) ref in selected else current?.id == account.id && current?.model == id
                        val title = option.name.ifBlank { id }
                        val subtitle = listOfNotNull(id.takeIf { it != title }, details[id]?.takeIf(String::isNotBlank)
                            ?: tr("Возможности не подтверждены")).joinToString(" · ")
                        ChoiceGroup {
                            NavigationRow(title, subtitle = subtitle, trailing = if (checked) Glyph.Check else null,
                                tint = if (!checked && selected.size == 3) Muted else Paper) {
                                if (!comparing) { vm.choose(id, account.id); dismiss() }
                                else if (checked) selected = selected - ref
                                else if (selected.size < 3) selected = selected + ref
                            }
                        }
                    }
                }
            }
            if (question != null) CardAction(tr("Сравнить ответы: {0}", selected.size),
                { vm.compare(question, selected); dismiss() }, selected.size in 2..3)
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
internal fun AssistantPicker(vm: ChatViewModel, dismiss: () -> Unit) {
    val book by vm.book.collectAsStateWithLifecycle()
    val current by vm.assistantId.collectAsStateWithLifecycle()
    val assistants = book?.assistants.orEmpty()
    if (assistants.isEmpty()) return
    SectionLabel(tr("Ассистенты"))
    ChoiceGroup {
        (listOf("" to "Kento") + assistants.map { it.id to it.name }).forEachIndexed { index, (id, name) ->
            if (index > 0) ChoiceDivider()
            NavigationRow(name, trailing = if (id == current) Glyph.Check else null) {
                vm.chooseAssistant(id)
                dismiss()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReplyDetails(vm: ChatViewModel?, row: Message, dismiss: () -> Unit) {
    val book = vm?.book?.collectAsStateWithLifecycle()?.value
    val provider = book?.profiles?.firstOrNull { it.id == row.connectionId }
    val total = remember(row.usage) { Usage.decode(row.usage) }
    val rounds = replyRounds(vm, row)
    val usage = remember(rounds, total) { rounds.reduceOrNull { sum, item -> sum + item } ?: total }
    val approximate = if (usage.guessed > 0) "≈ " else ""
    val speed = row.replySpeed(usage)
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = sheetColor,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 18.dp, end = 18.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("Подробности ответа"), color = Paper, fontSize = 19.sp)
            Detail(tr("Подключение"), provider?.accountLabel() ?: row.connectionId.ifBlank { "—" })
            Detail(tr("Модель"), row.model.ifBlank { "—" })
            if (usage.requests > 0) {
                Detail(tr("Входящие токены"), approximate + usage.input)
                Detail(tr("Исходящие токены"), approximate + usage.output)
                if (usage.cached > 0) Detail(tr("Из кэша"), usage.cached.toString())
                if (usage.reasoning > 0) Detail(tr("На рассуждения"), usage.reasoning.toString())
                Detail(tr("Расход"), usage.shownCost())
                if (total.requests > usage.requests) Detail(tr("Всего с фоновыми запросами и поиском"), total.shownCost())
            }
            contextLevel(row, rounds.firstOrNull())?.let { Detail(tr("Заполнение контекста"), it.label) }
            if (row.ttftMs > 0) Detail(tr("До первого фрагмента"), tr("{0} мс", row.ttftMs))
            if (row.genMs > 0) Detail(tr("Время ответа"), tr("{0} мс", row.genMs))
            if (speed != null) {
                val prefix = if (speed.native) "" else "≈ "
                Detail(tr("Скорость"), prefix + tr("{0} токенов/с", String.format(Locale.US, "%.1f", speed.perSecond)))
            }
            if (row.toolLog.isNotBlank()) ToolLogSection(row.toolLog)
        }
    }
}

@Composable
private fun Detail(name: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(name, Modifier.weight(1f), color = Muted, fontSize = 14.sp)
        Text(value, Modifier.weight(1f), color = Paper, fontSize = 15.sp)
    }
}
