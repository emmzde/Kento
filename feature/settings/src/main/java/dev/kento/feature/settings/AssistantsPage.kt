package dev.kento.feature.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.core.ui.Card
import dev.kento.data.settings.*
import java.util.UUID

@Composable
internal fun AssistantsPage(book: ProfileBook, vm: SettingsEditor) {
    var editing by remember { mutableStateOf<AssistantProfile?>(null) }
    var deleting by remember { mutableStateOf<AssistantProfile?>(null) }
    SectionLabel(tr("Для новых чатов"))
    ChoiceGroup(Card) {
        DropRow(tr("Ассистент"), book.activeAssistantId,
            linkedMapOf("" to "Kento") + book.assistants.associate { it.id to it.name }) { id ->
            vm.changeBook { it.copy(activeAssistantId = id) }
        }
    }
    Hint(tr("Kento использует три блока из раздела «Инструкции». В открытом чате ассистент меняется из бокового меню."))
    if (book.assistants.isNotEmpty()) ChoiceGroup(Card) {
        book.assistants.forEachIndexed { index, assistant ->
            if (index > 0) ChoiceDivider()
            val symbol = Glyph.entries.find { it.name == assistant.glyph } ?: Glyph.Person
            NavigationRow(assistant.name, icon = symbol, subtitle = assistant.modelId.ifBlank { tr("Основная модель") },
                trailing = Glyph.Edit) { editing = assistant }
        }
    }
    CardAction(tr("Создать ассистента"), {
        editing = AssistantProfile(UUID.randomUUID().toString(), "")
    }, book.assistants.size < 100)
    editing?.let { initial ->
        AssistantEditor(book, initial, { editing = null }, { deleting = initial }) { changed ->
            vm.changeBook { current ->
                val list = current.assistants
                current.copy(assistants = if (list.any { it.id == changed.id })
                    list.map { if (it.id == changed.id) changed else it } else list + changed)
            }
            editing = null
        }
    }
    deleting?.let { item ->
        EditPanel(tr("Удалить ассистента?"), { deleting = null }, {
            vm.changeBook { current ->
                current.copy(assistants = current.assistants.filterNot { it.id == item.id },
                    activeAssistantId = current.activeAssistantId.takeUnless { it == item.id }.orEmpty())
            }
            editing = null; deleting = null
        }, action = tr("Удалить")) { Text(item.name) }
    }
}

@Composable
private fun AssistantEditor(book: ProfileBook, initial: AssistantProfile, close: () -> Unit,
    remove: () -> Unit, save: (AssistantProfile) -> Unit) {
    var assistant by remember(initial.id) { mutableStateOf(initial) }
    var selecting by remember { mutableStateOf(false) }
    val ref = assistant.connectionId.takeIf { it.isNotBlank() }?.let { ModelRef(it, assistant.modelId) }
    val model = book.profiles.find { it.id == ref?.connectionId } ?: book.active
    val modelId = ref?.modelId ?: model.model
    val choices = listOf(Glyph.Person, Glyph.Book, Glyph.Brain, Glyph.Art, Glyph.Globe, Glyph.File, Glyph.Spark)
    val sampling = assistant.sampling
    val params = remember(initial.id) {
        mutableStateMapOf("temperature" to sampling.temperature?.toString().orEmpty(), "top_p" to sampling.topP?.toString().orEmpty(),
            "top_k" to sampling.topK?.toString().orEmpty(), "min_p" to sampling.minP?.toString().orEmpty(),
            "max_tokens" to sampling.maxTokens?.toString().orEmpty(), "frequency_penalty" to sampling.frequencyPenalty?.toString().orEmpty(),
            "presence_penalty" to sampling.presencePenalty?.toString().orEmpty(),
            "repetition_penalty" to sampling.repetitionPenalty?.toString().orEmpty(), "seed" to sampling.seed?.toString().orEmpty())
    }
    val adjusted = runCatching {
        fun field(name: String) = params[name]?.takeIf { it.isNotBlank() }
        fun decimal(name: String, range: ClosedFloatingPointRange<Double>) =
            field(name)?.toDouble()?.also { require(it.isFinite() && it in range) }
        Sampling(decimal("temperature", 0.0..2.0), decimal("top_p", 0.0..1.0),
            field("top_k")?.toInt()?.also { require(it in 0..1000) }, decimal("min_p", 0.0..1.0),
            field("max_tokens")?.toInt()?.also { require(it in 1..100_000_000) },
            decimal("frequency_penalty", -2.0..2.0), decimal("presence_penalty", -2.0..2.0),
            decimal("repetition_penalty", 0.0..5.0), field("seed")?.toLong())
    }.getOrNull()
    EditPanel(tr("Ассистент"), close, {
        save(assistant.copy(name = assistant.name.trim(), sampling = adjusted ?: sampling))
    }, assistant.name.isNotBlank() && adjusted != null && assistant.instructions.length <= 64_000) {
        FieldCard(tr("Имя"), assistant.name, { assistant = assistant.copy(name = it.take(100)) })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            choices.chunked(4).first().forEach { icon ->
                IconButton({ assistant = assistant.copy(glyph = icon.name) }) {
                    Symbol(icon, tr("Значок {0}", icon.name), if (assistant.glyph == icon.name) Accent else Muted, 24.dp)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            choices.drop(4).forEach { icon ->
                IconButton({ assistant = assistant.copy(glyph = icon.name) }) {
                    Symbol(icon, tr("Значок {0}", icon.name), if (assistant.glyph == icon.name) Accent else Muted, 24.dp)
                }
            }
        }
        FieldCard(tr("Инструкции"), assistant.instructions, { assistant = assistant.copy(instructions = it) },
            singleLine = false, minLines = 4)
        ChoiceGroup(Card) {
            NavigationRow(tr("Модель"), modelId.ifEmpty { tr("Выбрать") }, subtitle = model.displayName()) { selecting = true }
            val levels = model.levels(modelId)
            if (levels.isNotEmpty()) {
                ChoiceDivider()
                DropRow(tr("Рассуждения"), assistant.effort, linkedMapOf("" to tr("Авто")) + levels.associateWith { it }) {
                    assistant = assistant.copy(effort = it)
                }
            }
            ChoiceDivider()
            DropRow(tr("Память"), assistant.memoryMode, linkedMapOf("inherit" to tr("По умолчанию"), "on" to tr("Включена"),
                "off" to tr("Выключена"))) { assistant = assistant.copy(memoryMode = it) }
        }
        Fold(tr("Параметры модели")) {
            for (name in params.keys.sorted()) FieldCard(name, params[name].orEmpty(),
                { params[name] = it.replace(',', '.').take(22) }, placeholder = tr("По умолчанию"))
            if (adjusted == null) Hint(tr("Проверьте значения параметров"))
        }
        AssistantTools(book.tools, assistant.skillIds, assistant.disabledTools) { skills, disabled ->
            assistant = assistant.copy(skillIds = skills, disabledTools = disabled)
        }
        if (book.assistants.any { it.id == initial.id }) TextButton(remove) { Text(tr("Удалить"), color = Warning) }
    }
    if (selecting) ModelTarget(book, tr("Модель"), ref, { selecting = false }) { id, value ->
        assistant = assistant.copy(connectionId = id, modelId = value, effort = "")
    }
}

@Composable
internal fun PromptsPage(book: ProfileBook, vm: SettingsEditor) {
    var editing by remember { mutableStateOf<PromptTemplate?>(null) }
    var incoming by remember { mutableStateOf<List<PromptTemplate>?>(null) }
    var deleting by remember { mutableStateOf<PromptTemplate?>(null) }
    var search by remember { mutableStateOf("") }
    SectionLabel(tr("Библиотека промптов"))
    Hint(tr("Начните сообщение с /, выберите промпт и заполните переменные в двойных скобках: {{тема}}."))
    if (book.prompts.isNotEmpty()) {
        FieldCard(tr("Найти промпт"), search, { search = it })
        val matches = book.prompts.filter { it.name.contains(search, true) || it.text.contains(search, true) }
        if (matches.isNotEmpty()) ChoiceGroup(Card) {
            matches.forEachIndexed { index, prompt ->
                if (index > 0) ChoiceDivider()
                NavigationRow(prompt.name, subtitle = prompt.text.take(120), trailing = Glyph.Edit) { editing = prompt }
            }
        } else Hint(tr("Совпадений нет"))
    }
    CardAction(tr("Добавить промпт"), { editing = PromptTemplate(UUID.randomUUID().toString(), "", "") }, book.prompts.size < 500)
    JsonFiles("kento-prompts.json", { PromptLibrary.export(book) }) { incoming = PromptLibrary.import(it) }
    incoming?.let { items ->
        val merged = runCatching { PromptLibrary.merge(book.prompts, items) }.getOrNull()
        EditPanel(tr("Импортировать промпты?"), { incoming = null }, {
            vm.changeBook { it.copy(prompts = PromptLibrary.merge(it.prompts, items)) }
            incoming = null
        }, enabled = merged != null, action = tr("Добавить")) {
            if (merged == null) Text(tr("Не более 500 промптов"))
            else Text(tr("Новых промптов: {0}. Существующие не изменятся.", merged.size - book.prompts.size))
            Text(items.take(20).joinToString("\n") { it.name })
        }
    }
    editing?.let { initial ->
        var draft by remember(initial.id) { mutableStateOf(initial) }
        EditPanel(tr("Промпт"), { editing = null }, {
            val saved = draft.copy(name = draft.name.trim())
            vm.changeBook { b ->
                val list = b.prompts
                b.copy(prompts = if (list.none { it.id == saved.id }) list + saved else list.map { if (it.id == saved.id) saved else it })
            }
            editing = null
        }, PromptLibrary.validate(draft)) {
            FieldCard(tr("Название"), draft.name, { draft = draft.copy(name = it.take(100)) })
            FieldCard(tr("Текст промпта"), draft.text, { draft = draft.copy(text = it) }, singleLine = false, minLines = 6)
            if (draft.variables().isNotEmpty()) Hint(draft.variables().joinToString(" · "))
            if (book.prompts.any { it.id == initial.id }) TextButton({ deleting = initial }) { Text(tr("Удалить"), color = Warning) }
        }
    }
    deleting?.let { old ->
        EditPanel(tr("Удалить промпт?"), { deleting = null }, {
            vm.changeBook { b -> b.copy(prompts = b.prompts.filterNot { it.id == old.id }) }
            deleting = null; editing = null
        }, action = tr("Удалить")) { Text(old.name) }
    }
}
