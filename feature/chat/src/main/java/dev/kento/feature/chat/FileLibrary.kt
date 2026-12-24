package dev.kento.feature.chat

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.db.Attachment
import dev.kento.data.media.LocalMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LibraryType {
    ALL, PHOTOS, GENERATED, CONTENT, AUDIO;
    fun label() = when (this) {
        ALL -> tr("Все файлы")
        PHOTOS -> tr("Фото")
        GENERATED -> tr("Созданные изображения")
        CONTENT -> tr("Документы")
        AUDIO -> tr("Аудио")
    }
    fun accepts(a: Attachment): Boolean = when (this) {
        ALL -> true
        PHOTOS -> a.mime.startsWith("image/") && a.origin != "generated"
        GENERATED -> a.origin == "generated"
        CONTENT -> !a.mime.startsWith("audio/") && !a.mime.startsWith("image/")
        AUDIO -> a.mime.startsWith("audio/")
    }
}

private fun openFile(context: Context, local: LocalMedia, row: Attachment, share: Boolean) {
    try {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".capture", local.file(row), row.name)
        val request = if (share) Intent(Intent.ACTION_SEND).setType(row.mime).putExtra(Intent.EXTRA_STREAM, uri)
            else Intent(Intent.ACTION_VIEW).setDataAndType(uri, row.mime)
        request.clipData = ClipData.newRawUri(row.name, uri)
        request.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(request, row.name))
    } catch (_: Exception) {
        Toast.makeText(context, tr("На устройстве нет приложения для этого действия"), Toast.LENGTH_SHORT).show()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileLibrary(vm: ChatViewModel, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rows by remember(vm.media) { vm.media.dao.library() }.collectAsStateWithLifecycle(emptyList())
    val history by vm.history.collectAsStateWithLifecycle()
    val chats = remember(history, rows) {
        val names = history.associate { it.id to it.title }
        rows.associate { it.chatId to names.getOrDefault(it.chatId, it.name) }
    }
    var chat by rememberSaveable { mutableStateOf<String?>(null) }
    var group by rememberSaveable { mutableStateOf(LibraryType.ALL) }
    val list = remember(rows, chat, group) { rows.filter { group.accepts(it) && (chat == null || it.chatId == chat) } }
    var action by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by rememberSaveable { mutableStateOf<String?>(null) }
    val busy by vm.sending.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val row = rows.find { it.id == saving }
        saving = null
        val uri = result.data?.data
        if (result.resultCode == android.app.Activity.RESULT_OK && row != null && uri != null) scope.launch(Dispatchers.Main.immediate) {
            try {
                withContext(Dispatchers.IO) {
                    vm.media.file(row).inputStream().use { input ->
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output -> input.copyTo(output) }
                    }
                }
                Toast.makeText(context, tr("Файл сохранён"), Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { Toast.makeText(context, tr("Не удалось сохранить файл"), Toast.LENGTH_SHORT).show() }
        }
    }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Night).systemBarsPadding()) {
            ScreenBar(tr("Файлы"), close)
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    var expanded by remember { mutableStateOf(false) }
                    ChoiceGroup { NavigationRow(group.label(), trailing = Glyph.More) { expanded = true } }
                    DropdownMenu(expanded, { expanded = false }, containerColor = SurfaceHigh) {
                        LibraryType.entries.forEach { type ->
                            DropdownMenuItem({ Text(type.label()) }, { group = type; expanded = false })
                        }
                    }
                }
                Box(Modifier.weight(1f)) {
                    var expanded by remember { mutableStateOf(false) }
                    ChoiceGroup {
                        NavigationRow(chats[chat]?.take(30) ?: tr("Все чаты"), trailing = Glyph.More) { expanded = true }
                    }
                    DropdownMenu(expanded, { expanded = false }, containerColor = SurfaceHigh) {
                        DropdownMenuItem({ Text(tr("Все чаты")) }, { chat = null; expanded = false })
                        chats.forEach { (id, name) ->
                            DropdownMenuItem({ Text(name, maxLines = 2) }, { chat = id; expanded = false })
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (list.isEmpty()) item { Hint(tr("В этом разделе пока нет файлов")) }
                items(list, key = { it.id }) { file ->
                    val icon = when {
                        file.origin == "generated" -> Glyph.Art
                        file.mime.startsWith("image/") -> Glyph.Photo
                        file.mime.startsWith("audio/") -> Glyph.Wave
                        else -> Glyph.File
                    }
                    ChoiceGroup(Card) {
                        NavigationRow(file.name, icon = icon, trailing = Glyph.More,
                            subtitle = Formatter.formatShortFileSize(context, file.bytes) + " · " + chats[file.chatId].orEmpty()) {
                            action = file.id
                        }
                    }
                }
            }
        }
        rows.find { it.id == action }?.let { row ->
            ModalBottomSheet(onDismissRequest = { action = null }, containerColor = sheetColor) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    SectionLabel(row.name)
                    ChoiceGroup {
                        NavigationRow(tr("Открыть"), icon = Glyph.File) { action = null; openFile(context, vm.media, row, false) }
                        ChoiceDivider(true)
                        NavigationRow(tr("Поделиться"), icon = Glyph.Share) { action = null; openFile(context, vm.media, row, true) }
                        ChoiceDivider(true)
                        NavigationRow(tr("Сохранить как…"), icon = Glyph.Download) {
                            action = null
                            saving = row.id
                            try {
                                save.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                                    .setType(row.mime).putExtra(Intent.EXTRA_TITLE, row.name))
                            } catch (_: Exception) {
                                saving = null
                                Toast.makeText(context, tr("Не удалось сохранить файл"), Toast.LENGTH_SHORT).show()
                            }
                        }
                        if (!busy && !importing) {
                            ChoiceDivider(true)
                            NavigationRow(tr("Удалить"), icon = Glyph.Trash, tint = Warning, trailing = null) {
                                action = null; deleting = row.id
                            }
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                }
            }
        }
        rows.find { it.id == deleting }?.let { row ->
            AlertDialog(onDismissRequest = { deleting = null }, containerColor = Panel, shape = RoundedCornerShape(28.dp),
                title = { Text(tr("Удалить файл?")) }, text = { Text(tr("«{0}» исчезнет из чата и библиотеки. Текст переписки останется.", row.name)) },
                confirmButton = { TextButton({
                    deleting = null
                    vm.changeMedia { vm.media.deleteFile(row) }
                }, enabled = !busy && !importing) { Text(tr("Удалить"), color = Warning) } },
                dismissButton = { TextButton({ deleting = null }) { Text(tr("Отмена")) } })
        }
    }
}
