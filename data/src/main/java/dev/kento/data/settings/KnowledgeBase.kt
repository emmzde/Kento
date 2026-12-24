package dev.kento.data.settings

import android.app.Application
import dev.kento.core.text.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Untrusted directory data can suggest capabilities; it cannot change endpoints, auth or tool permissions. */
object KnowledgeBase {
    // AAPT expands .gz assets and strips the suffix. Downloaded copies remain gzip on disk.
    private const val SNAPSHOT = "knowledge/models.json"
    private const val MAX_BYTES = 16L * 1024 * 1024
    private data class Directory(val date: String, val rows: Map<String, JsonArray>)
    @Volatile private var current: Directory? = null
    // The model directory lives for the process. Never accept an Activity or a themed view context.
    @Volatile private var app: Application? = null
    private val http by lazy { OkHttpClient.Builder().callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build() }

    fun init(application: Application) { app = application }

    private fun read(raw: String): Directory {
        val obj = Json.parseToJsonElement(raw).jsonObject
        val date = obj.getValue("date").jsonPrimitive.content
        LocalDate.parse(date)
        val records = obj.getValue("models").jsonObject.entries.associate { (id, data) ->
            require(id.length in 1..1024 && data.jsonArray.size == 12)
            id.lowercase() to data.jsonArray
        }
        require(records.size >= 500)
        return Directory(date, records)
    }

    @Synchronized private fun directory(): Directory? {
        current?.let { return it }
        val context = app ?: return null
        val file = File(context.filesDir, "models.json.gz")
        return (runCatching { read(GZIPInputStream(file.inputStream()).bufferedReader().use { it.readText() }) }.getOrNull()
            ?: runCatching { read(context.assets.open(SNAPSHOT).bufferedReader().use { it.readText() }) }.getOrNull())
            ?.also { current = it }
    }

    suspend fun version(): String = withContext(Dispatchers.IO) {
        directory()?.let { tr("База от {0} · записей: {1}", it.date, it.rows.size) } ?: tr("База не загружена")
    }

    private fun get(url: String): ByteArray = http.newCall(Request.Builder().url(url).build()).execute().use {
        require(it.isSuccessful)
        val bytes = it.peekBody(MAX_BYTES + 1).bytes()
        require(bytes.size.toLong() in 1..MAX_BYTES)
        bytes
    }

    // This action is explicit and opt-in. Network errors never invalidate a working bundled or downloaded copy.
    suspend fun refresh() = withContext(Dispatchers.IO) {
        val context = requireNotNull(app)
        for ((name, url) in mapOf(
            "models.dev" to "https://raw.githubusercontent.com/anomalyco/models.dev/dev/LICENSE",
            "litellm" to "https://raw.githubusercontent.com/BerriAI/litellm/main/LICENSE")) {
            val expected = context.assets.open("licenses/$name.license.txt").use { it.readBytes() }
            check(MessageDigest.isEqual(get(url), expected))
        }
        val rows = linkedMapOf<String, JsonElement>()
        fun JsonObject.obj(key: String) = get(key) as? JsonObject ?: JsonObject(emptyMap())
        fun fetch(url: String) = Json.parseToJsonElement(get(url).decodeToString()).jsonObject
        fetch("https://models.dev/api.json").forEach { (provider, value) ->
            value.jsonObject.obj("models").forEach { (key, raw) ->
                val info = raw.jsonObject
                val costs = info.obj("cost")
                val limit = info.obj("limit")
                val modalities = info.obj("modalities")["input"] as? JsonArray
                rows["$provider/$key"] = buildJsonArray {
                    add(limit["context"] ?: JsonNull); add(limit["output"] ?: JsonNull)
                    add(info["tool_call"] ?: JsonNull)
                    add(JsonPrimitive(modalities?.contains(JsonPrimitive("image"))))
                    add(JsonPrimitive(modalities?.contains(JsonPrimitive("pdf"))))
                    add(info["reasoning"] ?: JsonNull)
                    for (field in listOf("input", "output", "cache_read")) add(costs[field] ?: JsonNull)
                    add("models.dev"); add(info["family"] ?: JsonNull); add(info["temperature"] ?: JsonNull)
                }
            }
        }
        val lite = fetch("https://raw.githubusercontent.com/BerriAI/litellm/main/model_prices_and_context_window.json")
        lite.forEach { (key, value) ->
            val info = value as? JsonObject ?: return@forEach
            val provider = info["litellm_provider"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            if (info["mode"]?.jsonPrimitive?.contentOrNull !in setOf("chat", "responses")) return@forEach
            val id = "$provider/" + key.removePrefix("$provider/")
            if (id !in rows) rows[id] = buildJsonArray {
                for (field in listOf("max_input_tokens", "max_output_tokens", "supports_function_calling",
                    "supports_vision", "supports_pdf_input", "supports_reasoning")) add(info[field] ?: JsonNull)
                for (field in listOf("input_cost_per_token", "output_cost_per_token", "cache_read_input_token_cost")) {
                    val valuePerMillion = info[field]?.jsonPrimitive?.doubleOrNull?.times(1_000_000)
                    add(JsonPrimitive(valuePerMillion?.takeIf { it.isFinite() && it >= 0.0 }))
                }
                add("LiteLLM"); add(JsonNull); add(JsonNull)
            }
        }
        val raw = buildJsonObject {
            put("date", LocalDate.now(ZoneOffset.UTC).toString())
            put("models", JsonObject(rows))
        }.toString()
        val validated = read(raw)
        val file = File(context.filesDir, "models.json.gz")
        val temp = File.createTempFile("models-", ".tmp", context.filesDir)
        try {
            GZIPOutputStream(temp.outputStream()).use { it.write(raw.toByteArray()) }
            check(temp.renameTo(file))
            current = validated
        } finally { temp.delete() }
    }

    /** Fuzzy guesses are shown only on the details screen. A guess must never opt a model into a feature. */
    suspend fun identity(s: Settings): String? = withContext(Dispatchers.IO) {
        val dir = directory() ?: return@withContext null
        val provider = when (s.provider) { "gemini" -> "google"; "qwen" -> "alibaba"; else -> s.provider }
        val match = ModelIdentity.find(provider, s.model, dir.rows.keys) ?: return@withContext null
        val label = when (match.confidence) {
            ModelIdentity.Confidence.EXACT -> tr("Точное совпадение в справочнике")
            ModelIdentity.Confidence.CANONICAL -> tr("Похожий идентификатор, тариф не переносится")
            ModelIdentity.Confidence.NORMALIZED -> tr("Возможное совпадение без версии, не подтверждено")
            ModelIdentity.Confidence.FAMILY -> tr("Предполагаемое семейство, не подтверждено")
        }
        label + ": " + match.id + " · " + dir.date
    }

    fun enrich(s: Settings, models: List<ModelOption>): List<ModelOption> {
        if (s.provider == "refuseless" || s.provider == "openuncensored") return models
        if (s.provider == "ollama") return models.map { it.copy(priceIn = 0.0, priceOut = 0.0, priceCached = 0.0, source = "Ollama") }
        val dir = directory() ?: return models
        val provider = when (s.provider) {
            "gemini" -> "google"
            "qwen" -> "alibaba"
            else -> s.provider
        }
        return models.map { model ->
            val id = model.id.removePrefix("models/").lowercase()
            val exact = dir.rows["$provider/$id"]
            val fallback = id.takeIf { '/' in it }?.let { dir.rows[it] }
            val record = exact ?: fallback ?: return@map model
            val source = (record[9] as? JsonPrimitive)?.contentOrNull.orEmpty() + " · " + dir.date
            val sources = model.sources.toMutableMap()
            fun <T> fill(key: String, old: T?, guess: T?): T? {
                if (old != null) return old
                if (guess != null) sources[key] = source
                return guess
            }
            fun at(i: Int) = record[i] as? JsonPrimitive
            fun positive(i: Int) = at(i)?.intOrNull?.takeIf { it in 1..100_000_000 }
            // Third-party hosts may charge a completely different rate for the same model identifier.
            fun price(i: Int) = if (exact == null) null else at(i)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }
            model.copy(
                contextLength = fill("context", model.contextLength, positive(0)),
                maxOutput = fill("output", model.maxOutput, positive(1)),
                tools = fill("tools", model.tools, at(2)?.booleanOrNull),
                vision = fill("vision", model.vision, at(3)?.booleanOrNull),
                pdf = fill("pdf", model.pdf, at(4)?.booleanOrNull),
                priceIn = fill("priceIn", model.priceIn, price(6)),
                priceOut = fill("priceOut", model.priceOut, price(7)),
                priceCached = fill("priceCached", model.priceCached, price(8)),
                sources = sources, source = model.source.ifBlank { if (sources.isEmpty()) "" else source })
        }
    }
}
