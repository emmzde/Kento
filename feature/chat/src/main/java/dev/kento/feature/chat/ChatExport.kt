package dev.kento.feature.chat

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.data.media.archive
import dev.kento.data.media.writeChats
import dev.kento.data.media.markdown
import kotlinx.coroutines.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun rememberChatExport(vm: ChatViewModel): (List<String>) -> Unit {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    var ids by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var show by rememberSaveable { mutableStateOf(false) }
    var json by rememberSaveable { mutableStateOf(false) }
    var thoughts by rememberSaveable { mutableStateOf(false) }
    var sources by rememberSaveable { mutableStateOf(true) }
    var preparing by remember { mutableStateOf(false) }
    fun fail() {
        val message = tr("Не удалось экспортировать чат")
        vm.problem.value = message
        Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val chosen = ids
        ids = emptyList()
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null || chosen.isEmpty()) return@rememberLauncherForActivityResult
        val asJson = json
        val includeThoughts = thoughts
        val includeSources = sources
        vm.viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(app.contentResolver.openOutputStream(uri, "wt")).bufferedWriter(Charsets.UTF_8).use {
                        vm.media.writeChats(it, chosen, asJson, includeThoughts, includeSources, vm.exportSecrets())
                    }
                }
                Toast.makeText(app, tr("Файл сохранён"), Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { fail() }
        }
    }
    fun write(asJson: Boolean) {
        json = asJson
        show = false
        val mime = if (asJson) "application/json" else "text/markdown"
        val extension = if (asJson) "json" else "md"
        try {
            save.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).setType(mime).addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_TITLE, "Kento.$extension"))
        } catch (_: Exception) {
            ids = emptyList()
            fail()
        }
    }
    fun print() {
        val chosen = ids
        val includeThoughts = thoughts
        val includeSources = sources
        preparing = true
        // Keep the WebView, PrintManager and any error Toast on Android's actual main looper.
        // The composition can supply a different continuation interceptor (e.g. Compose tests).
        scope.launch(Dispatchers.Main.immediate) {
            try {
                val html = withContext(Dispatchers.Default) {
                    val secrets = vm.exportSecrets()
                    buildString {
                        append(PRINT_HEAD)
                        for (id in chosen) {
                            currentCoroutineContext().ensureActive()
                            val chat = vm.media.archive(id, includeBranches = false)
                            append(printSection(chat.markdown(secrets, includeThoughts, includeSources)))
                            // Bound the print WebView's working set. Large batches can still be saved as MD/JSON.
                            check(length < 12_000_000)
                        }
                        append("</body></html>")
                    }
                }
                printChat(context, html)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { fail() }
            finally { show = false; preparing = false; ids = emptyList() }
        }
    }
    if (show) ModalBottomSheet(onDismissRequest = { if (!preparing) { show = false; ids = emptyList() } },
        containerColor = sheetColor, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
            SectionLabel(if (ids.size == 1) tr("Экспортировать") else tr("Выбрано: {0}", ids.size))
            if (preparing) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Hint(tr("Готовим документ для печати…"))
            } else {
                ChoiceGroup {
                    NavigationRow("Markdown", subtitle = tr("Текущая ветка и метаданные"), icon = Glyph.File) { write(false) }
                    ChoiceDivider(true)
                    NavigationRow("PDF", subtitle = tr("В диалоге печати выберите «Сохранить как PDF»"), icon = Glyph.File) { print() }
                    ChoiceDivider(true)
                    NavigationRow("JSON", subtitle = tr("Все ветки, рассуждения, источники и расход"), icon = Glyph.File) { write(true) }
                }
                Spacer(Modifier.height(16.dp))
                SectionLabel(tr("Для Markdown и PDF"))
                ChoiceGroup {
                    SwitchRow(tr("Рассуждения"), thoughts) { thoughts = it }
                    ChoiceDivider()
                    SwitchRow(tr("Источники"), sources) { sources = it }
                }
                Hint(tr("Файлы и картинки в экспорт не входят, сохраняются только их названия и данные."))
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    return { chats ->
        if (ids.isEmpty() && chats.isNotEmpty() && !preparing) {
            ids = chats.distinct()
            show = true
        }
    }
}
