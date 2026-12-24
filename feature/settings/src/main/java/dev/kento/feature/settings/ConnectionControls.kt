package dev.kento.feature.settings

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import dev.kento.core.ui.Card
import dev.kento.data.settings.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

internal fun Context.openKentoLink(url: String) {
    val address = url.toUri()
    if (address.scheme != "https" || address.host.isNullOrBlank()) return
    runCatching { startActivity(Intent(Intent.ACTION_VIEW, address)) }.onFailure {
        Toast.makeText(this, tr("Нет браузера для этой ссылки"), Toast.LENGTH_SHORT).show()
    }
}

internal fun Context.shareReport(book: ProfileBook, report: String) {
    val clean = dev.kento.data.log.Journal.mask(book.redact(report)).take(96 * 1024)
    val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, clean)
    runCatching { startActivity(Intent.createChooser(share, tr("Поделиться"))) }.onFailure {
        Toast.makeText(this, tr("Не удалось открыть меню отправки"), Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun DropRow(title: String, current: String, labels: Map<String, String>,
    subtitle: String = "", pick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        NavigationRow(title, labels[current] ?: current, subtitle = subtitle, trailing = Glyph.Down) { open = true }
        SettingsMenu(open, { open = false }) {
            labels.forEach { (id, label) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { open = false; pick(id) },
                    trailingIcon = if (id == current) { { Symbol(Glyph.Check, color = Accent, size = 18.dp) } } else null)
            }
        }
    }
}

@Composable
internal fun EditPanel(title: String, close: () -> Unit, confirm: () -> Unit,
    enabled: Boolean = true, action: String = tr("Сохранить"), content: @Composable ColumnScope.() -> Unit) {
    AlertDialog(onDismissRequest = close, containerColor = Panel, title = { Text(title) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content) },
        confirmButton = { TextButton(confirm, enabled = enabled) { Text(action) } },
        dismissButton = { TextButton(close) { Text(tr("Отмена")) } })
}

@Composable
internal fun Fold(title: String, summary: String = "", body: @Composable () -> Unit) {
    var show by remember { mutableStateOf(false) }
    ChoiceGroup(Card) {
        NavigationRow(title, summary, trailing = if (show) Glyph.Up else Glyph.Down) { show = !show }
    }
    if (show) body()
}

/** SAF only. The chosen document is parsed as data and never applied before its caller's confirmation. */
@Composable
internal fun JsonFiles(name: String, export: () -> String, read: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf("") }
    var output by remember { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val text = output
        output = null
        if (text != null && uri?.scheme == "content") scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(text.toByteArray()) }
                }
                problem = tr("Файл сохранён")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem = tr("Не удалось сохранить JSON") }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri?.scheme == "content") scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openInputStream(uri)).use { stream ->
                        val bytes = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val n = stream.read(buffer)
                            if (n == -1) break
                            require(n > 0 && bytes.size() + n <= 2 * 1024 * 1024)
                            bytes.write(buffer, 0, n)
                        }
                        bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
                    }
                }
                read(text)
                problem = ""
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem = tr("Проверьте формат JSON и размер файла (до 2 МБ)") }
        }
    }
    ChoiceGroup(Card) {
        NavigationRow(tr("Импорт JSON"), icon = Glyph.File) {
            runCatching { open.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                .onFailure { problem = tr("Не удалось открыть файл") }
        }
        ChoiceDivider()
        NavigationRow(tr("Экспорт JSON"), icon = Glyph.Download) {
            runCatching {
                output = export().also { require(it.toByteArray().size <= 2 * 1024 * 1024) }
                save.launch(name)
            }.onFailure { problem = tr("Проверьте JSON: секреты нельзя экспортировать") }
        }
    }
    if (problem.isNotBlank()) Hint(problem)
}

internal val roleNames get() = linkedMapOf("chat" to tr("Чат"), "background" to tr("Фоновая модель"),
    "image" to tr("Создание изображений"), "edit" to tr("Правка изображений"),
    "speech" to tr("Распознавание речи"), "tts" to tr("Озвучка"), "voice" to tr("Голосовой режим"))

@Composable
internal fun ModelTarget(book: ProfileBook, title: String, current: ModelRef?, close: () -> Unit,
    allowClear: Boolean = true, role: String = "chat", confirm: (String, String) -> Unit) {
    var id by remember { mutableStateOf(current?.connectionId ?: book.activeId) }
    val account = book.profiles.find { it.id == id } ?: book.active
    var model by remember(id) { mutableStateOf(current?.takeIf { it.connectionId == id }?.modelId.orEmpty()) }
    val choice = model.trim()
    EditPanel(title, close, { confirm(account.id, choice); close() },
        choice.isNotBlank() && choice.length <= 512 && choice.none { it.isISOControl() } && !account.needsReview) {
        ChoiceGroup(Card) {
            DropRow(tr("Подключение"), account.id, book.profiles.associate { it.id to it.displayName() },
                host(account.baseUrl)) { id = it }
        }
        if (account.needsReview) Hint(tr("Сначала подтвердите адрес подключения"))
        FieldCard(tr("Модель или её ID"), model, { model = it })
        val choices = remember(account, choice) {
            (account.modelIds(role) + book.images.catalog.filter {
                (role == "image" || role == "edit") && book.images.connectionId == account.id
            }.map { it.id })
                .distinct().filter { it.contains(choice, true) || account.option(it)?.name?.contains(choice, true) == true }
        }
        if (choices.isNotEmpty()) {
            ChoiceGroup(Card) {
                choices.take(20).forEachIndexed { index, option ->
                    if (index > 0) ChoiceDivider()
                    NavigationRow(account.option(option)?.name?.ifBlank { null } ?: option, subtitle = option,
                        trailing = if (option == choice) Glyph.Check else null) { model = option }
                }
            }
            if (choices.size > 20) Hint(tr("Уточните поиск, чтобы увидеть другие модели"))
        }
        if (allowClear) TextButton({ confirm("", ""); close() }) { Text(tr("Сброс")) }
    }
}

@Composable
internal fun Roles(book: ProfileBook, vm: SettingsEditor) {
    var editing by remember { mutableStateOf<String?>(null) }
    SectionLabel(tr("Назначение моделей"))
    ChoiceGroup(Card) {
        roleNames.entries.forEachIndexed { index, (role, label) ->
            if (index > 0) ChoiceDivider()
            val picked = book.forRole(role) ?: when (role) {
                "chat" -> book.active
                "background" -> book.backgroundSettings()
                else -> null
            }
            val value = when (role) {
                "image" -> book.imageEndpoint(false).generationModel
                "edit" -> book.imageEndpoint(true).editModel
                "speech" -> book.speech.model
                else -> picked?.model.orEmpty()
            }
            NavigationRow(label, value.ifBlank { tr("Выбрать") }, subtitle = picked?.displayName().orEmpty()) { editing = role }
        }
    }
    editing?.let { role ->
        val current = book.roles[role] ?: if (role == "chat") ModelRef(book.activeId, book.active.model) else null
        ModelTarget(book, roleNames.getValue(role), current, { editing = null }, role = role) { id, model -> vm.role(role, id, model) }
    }
    Hint(tr("Фоновая модель получает данные для названий, сводок и памяти. Укажите её отдельно, если не хотите использовать модель чата."))
}
