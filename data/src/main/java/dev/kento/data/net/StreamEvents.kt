package dev.kento.data.net

import dev.kento.core.text.tr
import dev.kento.llm.LlmEvent
import dev.kento.llm.ProtocolFailure

internal fun LlmEvent.delta(): Delta? = when (this) {
    is LlmEvent.Text -> Delta(value)
    is LlmEvent.Reasoning -> Delta(value, thinking = true)
    is LlmEvent.Replay -> Delta("", replay = value)
    is LlmEvent.Function -> Delta("", tool = call)
    is LlmEvent.Accounting -> Delta("", usage = value)
    is LlmEvent.End, is LlmEvent.Observation -> null
}

internal fun ProtocolFailure.userIssue(clean: (String) -> String = { it }): ProviderIssue {
    if (code == "cut") return StreamCut()
    val message = codeReason(code) ?: when (code) {
        "length" -> tr("Достигнут лимит ответа")
        "incomplete_tool" -> tr("Неполный вызов инструмента")
        "html" -> tr("Вместо ответа API пришла веб-страница. Проверьте адрес подключения")
        "catalog" -> tr("Неверный формат каталога моделей")
        "filtered" -> tr("Провайдер остановил ответ из-за фильтра содержимого")
        "malformed", "event_too_large" -> tr("Неверный формат потока")
        else -> tr("Провайдер прервал генерацию")
    }
    val detailText = clean(detail).takeIf(String::isNotBlank)?.let { ": " + it.take(300) }.orEmpty()
    return ProviderIssue(message + detailText, status, code = clean(code).take(80))
}
