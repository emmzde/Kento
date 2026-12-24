package dev.kento.feature.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.db.Conversation
import dev.kento.data.db.Folder
import dev.kento.data.db.Tag

@Composable
internal fun OrganizeActions(vm: ChatViewModel, chat: Conversation, dismiss: () -> Unit, edit: () -> Unit) {
    DropdownMenuItem(text = { Text(tr("Папка и теги")) }, leadingIcon = { Symbol(Glyph.Edit, size = 18.dp) },
        onClick = { dismiss(); edit() })
    DropdownMenuItem(text = { Text(if (chat.archived) tr("Вернуть из архива") else tr("В архив")) },
        leadingIcon = { Symbol(Glyph.Clock, size = 18.dp) }, onClick = { dismiss(); vm.toggleArchive(chat) })
}

@Composable
internal fun OrganizeDialog(vm: ChatViewModel, row: Conversation, dismiss: () -> Unit) {
    val folders by vm.folders.collectAsStateWithLifecycle()
    val tags by vm.tags.collectAsStateWithLifecycle()
    val links by vm.chatTags.collectAsStateWithLifecycle()
    val folderName = folders.find { it.id == row.folderId }?.name.orEmpty()
    val names = tags.filter { tag -> links.any { it.tagId == tag.id && it.chatId == row.id } }.map { it.name }
    var newFolder by rememberSaveable(row.id) { mutableStateOf<String?>(null) }
    var newLabels by rememberSaveable(row.id) { mutableStateOf<String?>(null) }
    val labels = newLabels ?: names.joinToString(", ")
    val group = newFolder ?: folderName
    AlertDialog(onDismissRequest = dismiss, containerColor = Panel, shape = RoundedCornerShape(28.dp),
        title = { Text(tr("Папка и теги")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FieldCard(tr("Папка"), group, { newFolder = it.take(80) }, placeholder = tr("Без папки"))
                if (folders.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton({ newFolder = "" }) { Text(tr("Без папки")) }
                    folders.forEach { f -> TextButton({ newFolder = f.name }) { Text(f.name) } }
                }
                FieldCard(tr("Теги через запятую"), labels, { newLabels = it }, singleLine = false, maxLines = 5)
                if (tags.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
                    tags.forEach { t ->
                        val list = labels.split(',', ';').map { it.trim().removePrefix("#") }.filter(String::isNotBlank)
                        val chosen = list.any { it.equals(t.name, true) }
                        TextButton({
                            newLabels = (if (chosen) list.filterNot { it.equals(t.name, true) } else list + t.name).joinToString(", ")
                        }) { Text("#" + t.name, color = if (chosen) Accent else Paper) }
                    }
                }
            }
        },
        confirmButton = { TextButton({ vm.organize(row.id, group, labels); dismiss() }) { Text(tr("Сохранить")) } },
        dismissButton = { TextButton(dismiss) { Text(tr("Отмена")) } })
}

@Composable
internal fun ChatFilters(archived: Boolean, toggleArchive: () -> Unit,
    folders: List<Folder>, folder: Folder?, setFolder: (String?) -> Unit,
    tags: List<Tag>, tag: Tag?, setTag: (String?) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        TextButton(toggleArchive) {
            Text(if (archived) tr("Все активные") else tr("Архив"), color = if (archived) Accent else Muted)
        }
        if (folders.isNotEmpty()) LabelFilter(folder?.name, tr("Все папки"), folders.map { it.id to it.name }, setFolder)
        if (tags.isNotEmpty()) LabelFilter(tag?.name?.let { "#$it" }, tr("Все теги"), tags.map { it.id to "#" + it.name }, setTag)
    }
}

@Composable
private fun LabelFilter(title: String?, any: String, options: List<Pair<String, String>>, choose: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton({ expanded = true }) {
            Text(title ?: any, Modifier.widthIn(max = 146.dp), color = if (title == null) Muted else Accent,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Symbol(Glyph.Down, size = 13.dp)
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = menuColor) {
            DropdownMenuItem(text = { Text(any) }, onClick = { choose(null); expanded = false })
            options.forEach { (id, value) ->
                DropdownMenuItem(text = { Text(value) }, onClick = { choose(id); expanded = false })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MemoryOptions(current: String, choose: (String) -> Unit, dismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = sheetColor) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(tr("Память в этом чате"), fontSize = 19.sp, color = Paper)
            ChoiceGroup {
                val options = listOf("inherit" to tr("Как в настройках"), "on" to tr("Включена"), "off" to tr("Выключена"))
                options.forEachIndexed { index, (value, label) ->
                    if (index > 0) ChoiceDivider()
                    NavigationRow(label, trailing = if (value == current) Glyph.Check else null) { choose(value); dismiss() }
                }
            }
            Hint(tr("Без памяти Kento не добавляет досье в запросы и не извлекает новые факты из этого чата."))
        }
    }
}
