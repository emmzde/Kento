package dev.kento.data.net

import android.content.Context
import android.util.AtomicFile
import dev.kento.core.text.tr
import dev.kento.data.log.Journal
import dev.kento.data.settings.SecretBox
import dev.kento.data.settings.Settings
import dev.kento.llm.Compatibility
import dev.kento.llm.Learning
import dev.kento.llm.Evidence
import dev.kento.llm.protocolForAddress
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.Executors

private fun Settings.credentials() =
    (allSecrets + listOfNotNull(apiKey, proxy?.username, proxy?.password) + compatibility.headers.values)
        .map(String::trim).filter(String::isNotEmpty).distinct().sortedByDescending(String::length)

internal fun Settings.redact(value: String): String {
    var safe = value
    for (secret in credentials()) {
        safe = safe.replace(secret, "[…]")
        val encoded = Json.encodeToString(secret).removeSurrounding("\"")
        if (encoded != secret) safe = safe.replace(encoded, "[…]")
    }
    return Journal.mask(safe)
}

/** Redact before cropping, even when a key straddles two streamed chunks or the log's size limit. */
internal class RequestCapture(private val settings: Settings) {
    private val margin = settings.credentials().maxOfOrNull { Json.encodeToString(it).length } ?: 0
    private val buffer = StringBuilder()
    fun request(raw: String) {
        if (margin <= 16_384) buffer.append(settings.redact(raw.take(6_000 + margin)).take(6_000)).append('\n')
    }
    fun append(value: String) {
        if (margin > 16_384) return
        val left = 12_000 + margin - buffer.length
        if (left > 0) buffer.append(value.take(left))
    }
    fun response(delta: Delta) {
        delta.tool?.let { append(it.name); append(": "); append(it.arguments) }
        if (delta.text.isNotEmpty()) append(delta.text)
        if (delta.usage != null) append("\n" + delta.usage)
    }
    override fun toString() = settings.redact(buffer.toString()).take(12_000)
}

@Serializable
private data class Attempt(
    val id: String, val model: String, val at: Long, val success: Boolean, val error: String,
    val firstMs: Long, val durationMs: Long, val output: Long, val log: String = "", val origin: String = "",
    val cost: Double? = null
)

@Serializable
private data class Rule(val id: String, val model: String, val origin: String, val value: String, val at: Long,
    val source: String = "response")

@Serializable
private data class History(val attempts: List<Attempt> = emptyList(), val rules: List<Rule> = emptyList())

/**
 * Billing lives in the ledger; this is only a seven-day reliability window. No request/response content is
 * retained unless the connection's switch is enabled. All persisted fields are encrypted, outside backup.
 */
object RequestHistory {
    private const val WEEK = 7L * 24 * 60 * 60 * 1000
    private const val MAX_ATTEMPTS = 512
    private const val MAX_LOGS = 24
    private val json = Json { ignoreUnknownKeys = true }
    private var history = History()
    private val io = Executors.newSingleThreadExecutor { work ->
        Thread(work, "Kento request history").apply { isDaemon = true }
    }
    private var box = SecretBox()
    private var target: AtomicFile? = null
    private var version = 0L

    // Verification is deliberately session-only. Other apps may use this key too; never rewrite the price
    // or the ledger from a balance difference. Discard windows with an unknown rate or a partial response.
    private data class Window(val origin: String, val before: Double, val since: Long, var estimate: Double = 0.0,
        var comparable: Boolean = true, val observed: Double? = null)
    private val windows = mutableMapOf<String, Window>()

    @Synchronized internal fun observeBalance(s: Settings, balance: Balance) {
        if (balance.currency != "USD" || !balance.amount.isFinite()) {
            windows.remove(s.id)
            return
        }
        val now = System.currentTimeMillis()
        val previous = windows[s.id]?.takeIf { it.origin == s.baseUrl && now - it.since in 0L..WEEK }
        val ratio = previous?.takeIf { it.comparable && it.estimate > 0 && it.before > balance.amount }?.let {
            ((it.before - balance.amount) / it.estimate).takeIf(Double::isFinite)
        }
        windows[s.id] = Window(s.baseUrl, balance.amount, now, observed = ratio ?: previous?.observed)
    }

    @Synchronized fun init(context: Context) {
        if (target != null) return
        val location = AtomicFile(File(context.noBackupFilesDir, "request-history.enc"))
        target = location
        val origin = box
        io.execute {
            val old = runCatching {
                val cipher = location.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
                json.decodeFromString<History>(origin.open(cipher))
            }.getOrNull() ?: return@execute
            synchronized(this) {
                if (origin !== box || version != 0L) return@synchronized
                history = trim(old)
            }
        }
    }

    private fun trim(value: History): History {
        val now = System.currentTimeMillis()
        val rows = value.attempts.filter { it.at >= now - WEEK }.takeLast(MAX_ATTEMPTS)
        var logs = 0
        val compact = rows.asReversed().map { row ->
            if (row.log.isNotEmpty() && ++logs > MAX_LOGS) row.copy(log = "") else row
        }.asReversed()
        val recent = value.rules.filter { it.at >= now - WEEK }
        val rules = recent.filter { it.source == "catalog" }.takeLast(2048) +
            recent.filterNot { it.source == "catalog" }.takeLast(512)
        return History(compact, rules)
    }

    private fun update(new: History) {
        history = trim(new)
        val file = target ?: return
        val ticket = ++version
        val snapshot = history
        val origin = box
        io.execute {
            if (synchronized(this) { version != ticket || origin !== box }) return@execute
            val encrypted = runCatching { origin.seal(json.encodeToString(snapshot)).toByteArray() }
                .getOrNull() ?: return@execute
            synchronized(this) {
                if (version != ticket || origin !== box) return@synchronized
                runCatching {
                    val stream = file.startWrite()
                    try { stream.write(encrypted); file.finishWrite(stream) }
                    catch (ex: Exception) { file.failWrite(stream); throw ex }
                }
            }
        }
    }

    @Synchronized internal fun record(s: Settings, success: Boolean, error: String, firstMs: Long,
        durationMs: Long, output: Long, log: String, observations: List<String>, cost: Double? = null) {
        val now = System.currentTimeMillis()
        val row = Attempt(s.id, s.model, now, success, s.redact(error).take(80), firstMs, durationMs, output,
            if (s.logRequests) s.redact(log).take(12_000) else "", s.baseUrl, cost)
        windows[s.id]?.takeIf { it.origin == s.baseUrl }?.let { window ->
            if (success && cost != null) window.estimate += cost
            else if (success || output > 0) window.comparable = false
        }
        val newRules = if (success && s.compatibility.forModel(s.model).autoTune) observations.distinct().filter { it.length <= 120 }.map {
            Rule(s.id, s.model, s.baseUrl, it, now)
        } else emptyList()
        val previous = history.rules.filterNot { old ->
            newRules.any { old.id == it.id && old.model == it.model && old.origin == it.origin && (
                it.value == old.value || !it.value.startsWith("omit:") && old.value.substringBefore(':') == it.value.substringBefore(':')
            ) }
        }
        update(History(history.attempts + row, previous + newRules))
    }

    @Synchronized fun read(connectionId: String): String =
        history.attempts.filter { it.id == connectionId && it.log.isNotEmpty() }.asReversed().joinToString("\n\n") {
            java.util.Date(it.at).toString() + " · " + it.durationMs + " ms\n" + it.log
        }

    @Synchronized fun clear(connectionId: String) {
        update(history.copy(attempts = history.attempts.map { if (it.id == connectionId) it.copy(log = "") else it }))
    }

    @Synchronized fun forget(connectionId: String) {
        windows.remove(connectionId)
        update(History(history.attempts.filterNot { it.id == connectionId }, history.rules.filterNot { it.id == connectionId }))
    }

    @Synchronized fun resetAll() {
        version++
        history = History()
        windows.clear()
        box = SecretBox()
        target?.delete()
    }

    private fun attempts(id: String, model: String): List<Attempt> {
        val cutoff = System.currentTimeMillis() - WEEK
        return history.attempts.filter { it.id == id && it.model == model && it.at >= cutoff }
    }

    @Synchronized fun stability(connectionId: String, model: String): String {
        val rows = attempts(connectionId, model)
        if (rows.isEmpty()) return tr("Нет запросов за 7 дней")
        val ok = rows.filter(Attempt::success)
        val ttft = ok.map { it.firstMs }.filter { it >= 0 }.average()
        val speed = ok.filter { it.output > 0 && it.durationMs > it.firstMs && it.firstMs >= 0 }
            .map { it.output * 1000.0 / (it.durationMs - it.firstMs) }.average()
        return listOfNotNull(
            tr("За 7 дней: {0} из {1} успешно", ok.size, rows.size),
            ttft.takeIf { it.isFinite() }?.let { tr("Первый токен: {0} мс", it.toLong()) },
            speed.takeIf { it.isFinite() }?.let { tr("≈ {0} токенов/с", it.toLong()) },
            windows[connectionId]?.observed?.let {
                tr("Изменение баланса / оценка: ×{0}", "%.3f".format(java.util.Locale.US, it))
            },
            rows.filterNot(Attempt::success).map { it.error }.filter(String::isNotBlank).distinct().take(4)
                .joinToString(", ").ifEmpty { null }
        ).joinToString(" · ")
    }

    @Synchronized internal fun sort(candidates: List<Settings>) = candidates.sortedByDescending { s ->
        val attempts = attempts(s.id, s.model)
        (attempts.count(Attempt::success) + 1.0) / (attempts.size + 2)
    }

    private fun rules(s: Settings): List<Rule> = history.rules.filter {
        it.id == s.id && it.origin == s.baseUrl && it.model == s.model && it.at >= System.currentTimeMillis() - WEEK
    }

    @Synchronized internal fun learn(s: Settings, value: String, source: String = "response") {
        val previous = history.rules.filterNot { it.id == s.id && it.model == s.model && it.origin == s.baseUrl &&
            (it.value == value || !value.startsWith("omit:") && it.value.substringBefore(':') == value.substringBefore(':')) }
        update(history.copy(rules = previous + Rule(s.id, s.model, s.baseUrl, value, System.currentTimeMillis(), source)))
    }

    /** Positive evidence only: a missed/limited test is not a negative capability. No fixture text is stored. */
    @Synchronized internal fun recordProbe(s: Settings, verified: Set<String>) {
        if (!s.compatibility.forModel(s.model).autoTune) return
        val retained = history.rules.filterNot {
            it.id == s.id && it.model == s.model && it.origin == s.baseUrl && it.value.substringBefore(':') in probeFields
        }
        val now = System.currentTimeMillis()
        val observations = verified.intersect(probeFields).map { Rule(s.id, s.model, s.baseUrl, "$it:verified", now, "probe") }
        update(history.copy(rules = retained + observations))
    }

    @Synchronized internal fun learnCatalogue(s: Settings, rows: List<dev.kento.llm.ModelInfo>) {
        if (!s.compatibility.autoTune) return
        val now = System.currentTimeMillis()
        val current = rows.flatMap { row ->
            Learning.declaredRules(row).map { value ->
                Rule(s.id, row.id, s.baseUrl, value, now, "catalog")
            }
        }
        val retained = history.rules.filterNot { it.id == s.id && it.origin == s.baseUrl && it.source == "catalog" }
        // Explicit corrections learned in a real request outrank a claim in the catalogue.
        if (current.isNotEmpty() || retained.size != history.rules.size) update(history.copy(rules = current + retained))
    }

    /** A successful response supersedes a prior route refusal, and entries expire after a week. */
    @Synchronized fun unavailable(s: Settings, model: String = s.model): Boolean =
        attempts(s.id, model).lastOrNull { it.origin == s.baseUrl && (it.success || it.error == "no_channel") }
            ?.error == "no_channel"

    internal fun catalogueProfile(s: Settings): Compatibility {
        val manual = s.compatibility.forModel(s.model)
        val explicit = if (s.provider == "custom" && manual.protocol == "auto" && manual.autoTune &&
            manual.chatPath.isBlank() && manual.modelsPath.isBlank()) protocolForAddress(s.baseUrl) else null
        return if (explicit == null) manual else manual.copy(protocol = explicit)
    }

    @Synchronized internal fun effective(s: Settings): Compatibility =
        Learning.apply(catalogueProfile(s), rules(s).map { it.value })

    /**
     * Keep the connection's manual defaults and per-model overrides. Promote successful discoveries only
     * for the selected model, never connection-wide. No account, host, proxy, attempts or raw traffic.
     */
    @Synchronized fun portable(s: Settings): Compatibility {
        val base = s.compatibility.copy(headers = emptyMap())
        val selected = base.forModel(s.model)
        val merged = if (s.model.isBlank() || !selected.autoTune) base else {
            val original = json.encodeToJsonElement(selected).jsonObject
            val effective = json.encodeToJsonElement(effective(s).copy(headers = emptyMap())).jsonObject
            val patch = effective.filter { (name, value) -> name in portableFields && value != original[name] }
            val fields = base.models[s.model].orEmpty().toMutableMap()
            fields.putAll(patch)
            val evidence = selected.evidence.toMutableMap()
            for (rule in rules(s)) {
                val field = rule.value.substringBefore(':')
                val target = ruleFields[field] ?: continue
                if (evidence[field]?.source == "manual" || evidence[target]?.source == "manual") continue
                if (target !in patch && field in portableFields) continue
                val value = rule.value.substringAfter(':')
                val note = value.takeIf { it in portableNotes }.orEmpty()
                evidence[target] = Evidence(rule.source, rule.at, if (rule.source == "catalog") 0.8 else 0.9,
                    note, rule.at + WEEK)
            }
            if (evidence != selected.evidence) fields["evidence"] = json.encodeToJsonElement(evidence)
            if (fields.isEmpty()) base else base.copy(models = base.models + (s.model to JsonObject(fields)))
        }
        return merged.withoutSecrets(s.credentials() + s.baseUrl)
    }

    private val probeFields = setOf("probeAnswer", "probeTools", "probeParallel", "probeMode",
        "probeVision", "probeUsage", "probeCache", "probeReasoning")
    private val ruleFields = probeFields.associateWith { it } + mapOf("reasoning" to "reasoning", "output" to "outputField",
        "stream_options" to "streamOptions", "role" to "systemRole", "replay" to "replay",
        "images" to "maxImages", "tool_choice" to "toolChoice", "omit" to "omit",
        "protocol" to "protocol", "thoughts" to "thoughts", "cache" to "cache", "engine" to "engine")
    private val portableFields = ruleFields.values.toSet() - probeFields - setOf("thoughts", "cache", "engine")
    private val portableNotes = setOf("verified", "reasoning", "reasoning_content", "reasoning_details", "tags",
        "thinking", "reported", "oneapi", "newapi", "litellm")

    @Synchronized fun learned(settings: Settings): String = rules(settings).joinToString("\n") {
        it.value + " · " + it.source + " · " + tr("до {0}", java.util.Date(it.at + WEEK).toString())
    }

    @Synchronized fun reset(settings: Settings) {
        update(history.copy(rules = history.rules.filterNot { it.id == settings.id && it.model == settings.model }))
    }
}
