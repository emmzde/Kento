package dev.kento.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.core.ui.Card
import dev.kento.data.settings.PromptTemplate

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AssistantActions(vm: ChatViewModel) {
    val book by vm.book.collectAsStateWithLifecycle()
    val current by vm.assistantId.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    Place(Glyph.Person, tr("Ассистенты")) { expanded = true }
    if (!expanded) return
    ModalBottomSheet({ expanded = false }, containerColor = Panel) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).navigationBarsPadding().verticalScroll(rememberScrollState())) {
            SectionLabel(tr("Ассистенты"))
            if (sending) Hint(tr("Дождитесь окончания ответа, чтобы сменить ассистента."))
            ChoiceGroup(Card) {
                NavigationRow("Kento", icon = Glyph.Spark, trailing = if (current.isBlank()) Glyph.Check else null) {
                    if (!sending) { vm.chooseAssistant(""); expanded = false }
                }
                book?.assistants.orEmpty().forEach { assistant ->
                    ChoiceDivider()
                    NavigationRow(assistant.name, subtitle = assistant.modelId, icon = Glyph.entries.find { it.name == assistant.glyph } ?: Glyph.Person,
                        trailing = if (current == assistant.id) Glyph.Check else null) {
                        if (!sending) { vm.chooseAssistant(assistant.id); expanded = false }
                    }
                }
            }
            Hint(tr("Добавить или изменить ассистента можно в настройках."))
            Spacer(Modifier.height(22.dp))
        }
    }
}

/** Only subscribe to the text inside this narrow component. Typing should not redraw the message list. */
@Composable
internal fun PromptSuggestions(vm: ChatViewModel) {
    val draft by vm.input.collectAsStateWithLifecycle()
    if (!draft.startsWith('/') || '\n' in draft || draft.length > 100) return
    val book by vm.book.collectAsStateWithLifecycle()
    val filter = draft.drop(1).trim()
    val prompts = book?.prompts.orEmpty().filter { it.name.contains(filter, ignoreCase = true) }
    if (prompts.isEmpty()) return
    var selected by remember { mutableStateOf<PromptTemplate?>(null) }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 178.dp).padding(horizontal = 14.dp)) {
        items(prompts, key = { it.id }) { prompt ->
            NavigationRow(prompt.name, icon = Glyph.File, subtitle = prompt.text.lineSequence().firstOrNull().orEmpty()) {
                if (prompt.variables().isEmpty()) vm.insertPrompt(prompt.text) else selected = prompt
            }
        }
    }
    selected?.let { template ->
        val values = remember(template) { mutableStateMapOf<String, String>() }
        val variables = remember(template) { template.variables() }
        AlertDialog(onDismissRequest = { selected = null }, containerColor = Panel,
            title = { Text(template.name, color = Paper) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    variables.forEach { name -> FieldCard(name, values[name].orEmpty(), { values[name] = it }) }
                    Hint(template.render(values))
                }
            },
            dismissButton = { TextButton({ selected = null }) { Text(tr("Отмена")) } },
            confirmButton = {
                TextButton(onClick = { vm.insertPrompt(template.render(values)); selected = null },
                    enabled = variables.all { !values[it].isNullOrBlank() }) { Text(tr("Вставить")) }
            })
    }
}
