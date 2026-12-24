package dev.kento.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.text.tr
import dev.kento.core.ui.*
import java.time.LocalDate

/** Never persist a password in saved instance state or downgrade a pending encrypted export to a ZIP. */
@Composable
internal fun BackupPage(vm: SettingsEditor) {
    val resolver = LocalContext.current.contentResolver
    val state by vm.backupState.collectAsStateWithLifecycle()
    val busy = state.startsWith("…")
    var encrypted by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    fun clear() { password = ""; confirmation = "" }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) vm.saveBackup { checkNotNull(resolver.openOutputStream(uri, "wt")) }
    }
    val protect = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (!encrypted || password.isBlank() || password != confirmation) {
            vm.backupState.value = tr("!Введите пароль заново")
        } else {
            vm.saveBackup(password.toCharArray()) { checkNotNull(resolver.openOutputStream(uri, "wt")) }
            clear()
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            vm.restoreBackup(if (encrypted) password.toCharArray() else null) { checkNotNull(resolver.openInputStream(uri)) }
            clear()
        }
    }
    Spacer(Modifier.height(4.dp))
    Hint(tr("Чаты со всеми ветками, вложения, досье, расход и настройки. Временные чаты, журнал и ключи не входят."))
    ChoiceGroup(Card) {
        SwitchRow(tr("Копия с паролем"), encrypted, tr("Для сохранения и восстановления"), enabled = !busy) {
            encrypted = it
            clear()
        }
    }
    if (encrypted) {
        Hint(tr("Пароль нельзя восстановить. Для новой копии введите не менее 8 символов дважды. Чтобы открыть копию, заполните только первое поле."))
        SecretField(tr("Пароль копии"), password, { password = it.take(512) }, revealable = false)
        SecretField(tr("Повторите для сохранения"), confirmation, { confirmation = it.take(512) }, revealable = false)
        if (confirmation.isNotEmpty() && confirmation != password) Hint(tr("Пароли не совпадают"))
    } else {
        Hint(tr("Обычный ZIP не защищён: любой, у кого есть файл, сможет прочитать чаты."))
    }
    fun choose(launch: () -> Unit) = runCatching(launch).onFailure { vm.backupState.value = tr("!Не удалось открыть выбор файла") }
    val valid = password.isNotBlank() && password.length >= 8 && password == confirmation
    CardAction(tr("Сохранить копию"), {
        val name = "Kento-" + LocalDate.now()
        choose { if (encrypted) protect.launch("$name.kento") else save.launch("$name.zip") }
    }, enabled = !busy && (!encrypted || valid))
    CardAction(tr("Восстановить из копии"), {
        choose { open.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }
    }, enabled = !busy && (!encrypted || password.isNotBlank()))
    if (state.isNotBlank()) Notice(state.removePrefix("…").removePrefix("!"),
        Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        tone = if (state.startsWith("!")) Tone.Problem else Tone.Info, pulse = busy)
    Hint(tr("Существующие чаты и подключения не заменяются. На новом устройстве проверьте адреса и заново введите ключи."))
    Hint(tr("Логин и пароль прокси не сохраняются. Укажите их заново и проверьте прокси и резервные маршруты перед подтверждением подключения."))
}
