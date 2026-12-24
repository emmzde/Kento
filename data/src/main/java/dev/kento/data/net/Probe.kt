package dev.kento.data.net

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import dev.kento.core.text.tr
import dev.kento.data.settings.Settings
import dev.kento.llm.Adapter
import dev.kento.llm.Learning
import dev.kento.llm.localAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.util.Base64

/** Explicit synthetic requests only. No conversations, facts, external tools, or secondary hosts. */
internal object Probe {
    private const val MAX_CALLS = 12
    private const val MAX_TOKENS = 4_000
    private const val MAX_USD = 0.05

    private val limitFields = setOf("max_tokens", "max_completion_tokens", "max_output_tokens", "options",
        "generationConfig", "n", "best_of", "candidateCount", "num_predict", "maxOutputTokens")
    private fun unbounded(s: Settings): Boolean {
        val p = s.compatibility.forModel(s.model)
        return p.extra.isNotEmpty() || p.outputField.isNotBlank() && p.outputField !in setOf("max_tokens", "max_completion_tokens") ||
            p.omit.any(limitFields::contains) || p.rename.any { it.key in limitFields || it.value in limitFields } ||
            p.reasoningLevels.isNotEmpty()
    }

    fun estimate(s: Settings): Double? {
        if (!s.configured || s.model.isBlank() || !validBase(s.baseUrl) || unbounded(s)) return null
        // A local address alone is not proof of a free model: Ollama can forward cloud requests too.
        if (s.provider == "ollama" && (s.model.contains("cloud", ignoreCase = true) ||
                s.baseUrl.toHttpUrlOrNull()?.host?.let(::localAddress) != true)) return null
        val info = s.option() ?: return null
        if (!info.available || info.id != s.model || info.kind !in setOf("", "chat")) return null
        val input = info.priceIn ?: return null
        val output = info.priceOut ?: return null
        val prices = listOfNotNull(input, output, info.priceCached, info.priceCacheWrite, info.longContext?.priceIn,
            info.longContext?.priceCacheWrite,
            info.longContext?.priceOut, info.longContext?.priceCached)
        val fee = info.pricePerRequest ?: 0.0
        if (!fee.isFinite() || fee < 0 || prices.any { !it.isFinite() || it < 0.0 }) return null
        return (fee * MAX_CALLS + prices.max() * MAX_TOKENS / 1_000_000.0).takeIf { it <= MAX_USD }
    }

    private val schema = Json.parseToJsonElement("""[
        {"type":"function","function":{"name":"echo_probe","description":"Echo the supplied word.",
        "parameters":{"type":"object","properties":{"word":{"type":"string"}},"required":["word"],"additionalProperties":false}}}
    ]""").jsonArray

    suspend fun run(original: Settings, image: (String) -> String = ::picture,
        send: (Settings, List<Turn>, JsonArray?, String?, Int, String?) -> Flow<Delta>
    ): String = withContext(Dispatchers.IO) {
        if (unbounded(original))
            throw ProviderIssue(tr("Для проверки убери переопределения лимита вывода и дополнительные поля"))
        val ceiling = estimate(original) ?: throw ProviderIssue(tr("Нет безопасной оценки стоимости проверки"))
        var s = original.copy(fallbacks = emptyList(), logRequests = false)
        val found = mutableListOf<String>()
        val verified = mutableSetOf<String>()
        var count = 0
        var tokens = 0L
        var usd = 0.0
        var cache = false
        var reported = false
        var seenReasoning = false
        val attempts = mutableListOf<String>()

        suspend fun tryCall(turns: List<Turn>, tools: JsonArray? = null, choice: String? = null,
            effort: String? = s.quietEffort(), output: Int = 48, imageReserve: Int = 0, reserveCalls: Int = 1): List<Delta> {
            var change: String? = null
            while (true) {
                val adapted = Adapter(s.provider, RequestHistory.effective(s))
                val wire = canonical(s, turns.map { it.copy(images = emptyList()) }, tools,
                    toolChoice = choice, maxTokens = output, effort = effort)
                // UTF-8 size of the entire serialized fixture includes schemas, role wrappers and the replay.
                val payload = adapted.payload(wire)
                val bound = when (adapted.protocol) {
                    "ollama" -> payload["options"]?.jsonObject?.get("num_predict")
                    "gemini" -> payload["generationConfig"]?.jsonObject?.get("maxOutputTokens")
                    "responses" -> payload["max_output_tokens"]
                    "anthropic" -> payload["max_tokens"]
                    else -> payload["max_tokens"] ?: payload["max_completion_tokens"]
                }?.jsonPrimitive?.intOrNull
                if (bound == null || bound !in 1..output)
                    throw ProviderIssue(tr("Нет безопасной оценки стоимости проверки"))
                val input = payload.toString().toByteArray().size + imageReserve
                val projected = priced(null, s.option(), input.toLong(), output.toLong())
                val remaining = MAX_TOKENS - tokens
                val window = s.option()?.contextLength ?: Int.MAX_VALUE
                if (projected.unpriced > 0 || count + reserveCalls > MAX_CALLS ||
                    input.toLong() + output > minOf(remaining / reserveCalls, window.toLong()) ||
                    usd + projected.cost * reserveCalls > ceiling || usd + projected.cost * reserveCalls > MAX_USD ||
                    usd > 0.0 && usd >= ceiling) return emptyList()
                count++
                try {
                    val result = send(s, turns, tools, choice, output, effort).toList()
                    val totals = result.lastNotNullOfOrNullSafe()
                    val spent = priced(totals, s.option(), input.toLong(), output.toLong())
                    tokens += maxOf(spent.input, input.toLong()).coerceAtMost(MAX_TOKENS.toLong()) +
                        maxOf(spent.output, output.toLong()).coerceAtMost(MAX_TOKENS.toLong())
                    usd += spent.cost
                    if (totals != null) reported = true
                    if (spent.cached > 0) cache = true
                    if (result.hasReasoning()) seenReasoning = true
                    change?.let { RequestHistory.learn(s, it, source = "probe") }
                    return result
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) {
                    tokens += input + output
                    val issue = error as? ProviderIssue
                    if (issue == null || issue.status !in setOf(400, 422) ||
                        issue.code in setOf("local_spending_limit", "insufficient_quota", "invalid_key", "key_expired", "region"))
                        throw error
                    val rule = issue.correction
                    if (change == null && rule != null && !Adapter(s.provider).native) {
                        val previous = RequestHistory.effective(s)
                        val next = Learning.apply(previous, listOf(rule))
                        if (next != previous) {
                            s = s.copy(compatibility = next)
                            change = rule
                            continue
                        }
                    }
                    // A rejected optional field can be reported and skipped, never a billing or transport fault.
                    if (count == 1) throw error
                    attempts += diagnostic(s, error)
                    return emptyList()
                }
            }
        }

        val marker = listOf(Turn("system", "The marker is KENTO."),
            Turn("user", "Reply with the marker only."))
        val plain = tryCall(marker)
        val answered = plain.filterNot { it.thinking }.joinToString("") { it.text }.trim().equals("KENTO", true)
        if (answered) verified += "probeAnswer"
        found += tr("Ответ: {0}", mark(answered))
        if (s.supportsTools()) {
            val turns = listOf(Turn("user", "Call echo_probe with word KENTO and again with word CHECK."))
            val first = tryCall(turns, schema, "echo_probe", output = 96)
            val calls = first.mapNotNull { it.tool }
            val words = calls.mapNotNull { call ->
                if (call.name != "echo_probe") return@mapNotNull null
                runCatching {
                    val args = Json.parseToJsonElement(call.arguments).jsonObject
                    args.str("word")?.takeIf { args.size == 1 && it in setOf("KENTO", "CHECK") }
                }.getOrNull()
            }
            val valid = calls.size in 1..2 && calls.size == words.size && calls.size == words.distinct().size &&
                calls.map { it.id }.distinct().size == calls.size
            val completed = if (!valid) false else {
                val assistant = Turn("assistant", first.filterNot { it.thinking }.joinToString("") { it.text },
                    calls = calls, reasoning = first.filter { it.thinking }.joinToString("") { it.text })
                val results = calls.map { Turn("tool", it.arguments, callId = it.id) }
                tryCall(turns + assistant + results, schema, "none").any { it.text.isNotBlank() && !it.thinking }
            }
            if (completed) verified += "probeTools"
            if (completed && words.size == 2) verified += "probeParallel"
            found += tr("Инструменты: {0}", mark(completed))
            found += tr("Параллельные вызовы: {0}", mark(completed && words.size == 2))
        }
        val level = s.levels().lastOrNull()?.takeUnless { it in listOf("off", "none") || it == s.quietEffort() }
        if (level != null) {
            val high = tryCall(marker, effort = level, output = 128)
            // Same input, two advertised modes. Seeing thoughts alone does not prove a switch works.
            val changed = plain.isNotEmpty() && high.isNotEmpty() && !plain.hasReasoning() && high.hasReasoning()
            if (changed) verified += "probeMode"
            found += tr("Изменение режима: {0}", mark(changed))
        }
        found += tr("Рассуждения: {0}", mark(seenReasoning))
        // Remote image token pricing varies by resolution, model and detail. Only test vision without a charge.
        if (count < MAX_CALLS && tokens + 640 <= MAX_TOKENS && usd <= ceiling && ceiling == 0.0 &&
            s.option()?.vision != false && localAddress(s.baseUrl.toHttpUrlOrNull()?.host.orEmpty())) {
            val number = kotlin.random.Random.nextInt(1000, 10_000).toString()
            val matches = tryCall(listOf(Turn("user", "Read the digits in this image.", listOf(image(number)))),
                imageReserve = 512).joinToString("") { if (it.thinking) "" else it.text }.contains(number)
            if (matches) verified += "probeVision"
            found += tr("Зрение: {0}", mark(matches))
        } else found += tr("Зрение: не проверено")
        if (!cache && tokens < 1600) {
            // Reserve both requests before sending the prefix. Its actual token count depends on the tokenizer.
            val size = minOf(750, ((MAX_TOKENS - tokens) / 4 - 160).toInt())
            val shared = listOf(Turn("user", "Read the pattern and reply OK: " + "x!".repeat(size)))
            if (tryCall(shared, output = 16, reserveCalls = 2).isNotEmpty()) tryCall(shared, output = 16)
        }
        if (cache) verified += "probeCache"
        if (reported) verified += "probeUsage"
        if (seenReasoning) verified += "probeReasoning"
        RequestHistory.recordProbe(original, verified)
        found += tr("Кэш: {0}", mark(cache))
        found += tr("Учёт токенов: {0}", mark(reported))
        found += tr("Запросов: {0}, ≈ {1} USD", count, "%.6f".format(java.util.Locale.US, usd))
        (found + attempts.distinct().take(3)).joinToString("\n")
    }

    private fun List<Delta>.hasReasoning() = any { it.thinking && it.text.isNotBlank() || (it.usage?.reasoning ?: 0) > 0 }
    private fun List<Delta>.lastNotNullOfOrNullSafe() = asReversed().firstNotNullOfOrNull { it.usage }
    private fun mark(value: Boolean) = if (value) "✓" else tr("не подтверждено")
    private fun picture(text: String): String {
        val bmp = Bitmap.createBitmap(144, 60, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            canvas.drawText(text, 13f, 46f, Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 46f; color = Color.BLACK })
            val bytes = ByteArrayOutputStream()
            check(bmp.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray())
        } finally { bmp.recycle() }
    }
}
