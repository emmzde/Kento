package dev.kento.data.net

import dev.kento.core.text.tr
import dev.kento.data.settings.Settings
import dev.kento.llm.Compatibility
import dev.kento.llm.Learning
import okhttp3.Response

/** Translate only clear API failures into capability changes. A generic 400 never disables tools. */
internal fun checkStatus(response: Response, s: Settings, p: Compatibility, catalog: Boolean = false) {
    if (response.isSuccessful) return
    if (response.code == 407) throw proxyAuth()
    val raw = s.redact(runCatching { response.peekBody(16_384).string() }.getOrDefault(""))
    val html = raw.trimStart().startsWith('<')
    val classified = Learning.classify(raw)
    val code = classified ?: errorCode(raw)?.take(80)
    val reason = when {
        html -> tr("Вместо ответа API пришла веб-страница. Проверьте адрес подключения")
        code == "region" -> tr("Подключение недоступно в этом регионе. Проверьте региональный адрес")
        code == "no_channel" -> tr("Модель недоступна в вашей группе")
        code == "unsupported_tools" -> tr("Эта модель не поддерживает вызов инструментов")
        code == "context" -> tr("Полный запрос превышает контекст модели. Выберите большее окно или разделите сообщение")
        else -> codeReason(code) ?: when (response.code) {
            401 -> tr("Проверьте API-ключ")
            403 -> tr("Провайдер отклонил доступ. Проверьте права ключа")
            402 -> tr("Недостаточно средств на счёте API")
            404 -> if (catalog) tr("Каталог не найден. Проверьте адрес API и путь к моделям") else tr("Проверьте ID модели")
            429 -> tr("Превышен лимит запросов")
            413 -> tr("Запрос с вложениями превышает лимит провайдера. Разделите сообщение")
            524 -> tr("Шлюз не дождался ответа модели")
            400, 422 -> when {
                "image" in raw.lowercase() -> tr("Провайдер отклонил изображение. В настройках модели можно выбрать локальный OCR")
                "reasoning" in raw.lowercase() -> tr("Модель не принимает этот уровень рассуждений")
                else -> tr("Провайдер отклонил запрос")
            }
            else -> tr("Ошибка подключения к провайдеру")
        }
    }
    val after = response.header("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(0, 30)?.times(1000)
    val detail = if (html) null else runCatching { errorDetail(raw, s.apiKey) }.getOrNull()
    val correction = if (!html && !catalog) Learning.correction(response.code, raw, p) else null
    val rule = p.errors.entries.firstOrNull { raw.contains(it.key, ignoreCase = true) }?.value
    val issue = when {
        html -> "html"
        rule == "stop" -> "manual_stop"
        rule == "retry" && response.code in 500..599 -> "manual_retry"
        else -> code
    }
    throw ProviderIssue("$reason (HTTP " + response.code + ")" + (detail?.let { ": $it" } ?: ""),
        response.code, after, issue, correction)
}
