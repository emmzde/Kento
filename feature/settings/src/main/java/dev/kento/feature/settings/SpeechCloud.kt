package dev.kento.feature.settings

import dev.kento.core.text.tr

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.kento.core.ui.*
import dev.kento.data.media.SpeechPresets
import dev.kento.data.settings.SpeechEndpoint

/** Role-based dictation and the legacy standalone OpenAI-compatible endpoint. */
@Composable
internal fun SpeechCloud(endpoint: SpeechEndpoint, vm: SettingsEditor) {
    val current by vm.book.collectAsStateWithLifecycle()
    val book = current ?: return
    var presets by remember { mutableStateOf(false) }
    val checking by vm.checkingSpeech.collectAsStateWithLifecycle()
    val uri = LocalUriHandler.current
    val preset = SpeechPresets.all.firstOrNull { it.baseUrl == endpoint.baseUrl.trim().trimEnd('/') }
    val options = book.voice
    SectionLabel(tr("Голосовой режим"))
    ChoiceGroup(Card) {
        SwitchRow(tr("Голосовой режим при вызове помощника"), options.assistantVoice,
            subtitle = tr("Если Kento выбран помощником Android. Запись начинается после нажатия.")) { enabled ->
            vm.changeBook { it.copy(voice = it.voice.copy(assistantVoice = enabled)) }
        }
    }
    Hint(tr("Для разговора удерживайте микрофон в чате. Выбор моделей распознавания, озвучки и разговора — в разделе «Модели»."))
    if (book.forRole("tts") != null) {
        FieldCard(tr("Голос для озвучки"), options.speechVoice, { name ->
            vm.changeBook { it.copy(voice = it.voice.copy(speechVoice = name.take(128))) }
        }, placeholder = "alloy")
    } else Hint(tr("Озвучка на устройстве"))
    if (book.forRole("voice") != null) {
        FieldCard(tr("Голос для разговора"), options.realtimeVoice, { name ->
            vm.changeBook { it.copy(voice = it.voice.copy(realtimeVoice = name.take(128))) }
        }, placeholder = tr("По умолчанию"))
        Hint(tr("Для прямого голосового соединения выберите модель Gemini Live или OpenAI Realtime."))
    }
    SectionLabel(tr("Облачное распознавание"))
    Hint(tr("Проверка отправит сервису полсекунды тишины. Сервис может взять плату за запрос."))
    if (endpoint.connectionId.isNotBlank()) {
        // Do not edit a copied connection key or proxy here. Model roles are the source of truth.
        Hint(tr("Модель: {0}. Изменить подключение можно в разделе «Модели».", endpoint.model))
        CardAction(if (checking) tr("Проверяем…") else tr("Проверить"), vm::checkSpeech, enabled = !checking && endpoint.configured)
        CardAction(tr("Отключить облачное распознавание"), { vm.changeBook { it.withRole("speech", "", "") } })
        return
    }
    Hint(tr("После записи вся фраза передаётся выбранному сервису. Для распознавания на устройстве оставьте этот раздел пустым."))
    ChoiceGroup(Card) {
        Box {
            NavigationRow(tr("Сервис"), preset?.name ?: if (endpoint.configured) tr("Свой сервер") else tr("Не задан"),
                trailing = Glyph.Down) { presets = true }
            SettingsMenu(presets, { presets = false }) {
                SpeechPresets.all.forEach { p -> DropdownMenuItem(text = { Text(p.name + " · " + p.model) }, onClick = {
                    presets = false; vm.editSpeech { it.copy(baseUrl = p.baseUrl, model = p.model) }
                }) }
                DropdownMenuItem(text = { Text(tr("Свой сервер")) }, onClick = { presets = false; vm.editSpeech { it.copy(baseUrl = "", model = "") } })
            }
        }
    }
    FieldCard("Base URL", endpoint.baseUrl, { v -> vm.editSpeech { it.copy(baseUrl = v) } }, placeholder = "https://…/v1",
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri))
    FieldCard(tr("Модель"), endpoint.model, { v -> vm.editSpeech { it.copy(model = v) } }, placeholder = "whisper-large-v3-turbo")
    SecretField(tr("API-ключ"), endpoint.apiKey, { v -> vm.editSpeech { it.copy(apiKey = v) } })
    CardAction(if (checking) tr("Проверяем…") else tr("Проверить"), vm::checkSpeech, enabled = !checking && endpoint.configured)
    if (preset != null && endpoint.apiKey.isBlank()) CardAction(tr("Получить ключ {0}", preset.name), { uri.openUri(preset.keyPage) })
    if (endpoint.configured) CardAction(tr("Отключить облачное распознавание"), { vm.editSpeech { SpeechEndpoint() } })
}
