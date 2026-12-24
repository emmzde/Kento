package dev.kento.data.web

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A page the research came across: [read] when Kento opened it, otherwise a search result the model saw. */
@Serializable
data class Visit(val url: String, val title: String = "", val read: Boolean = false,
    val excerpt: String = "", val published: String? = null) {
    val host: String get() = url.toHttpUrlOrNull()?.host?.removePrefix("www.") ?: url.take(40)
}

/**
 * The research behind one reply, for the "searched N sites" line and the sources sheet: queries in order, every page
 * met, [at] the length of the reply text when the first search began (the preamble before it stays above the line)
 * and how long the research took.
 */
@Serializable
data class Trail(val queries: List<String> = emptyList(), val visits: List<Visit> = emptyList(), val at: Int = -1,
    val seconds: Int = 0, val stage: String = "", val plan: List<String> = emptyList()) {
    val sites: List<String> get() = visits.map { it.host }.distinct()
    val read: List<Visit> get() = visits.filter { it.read }
    val isEmpty get() = queries.isEmpty() && visits.isEmpty()
    fun source(url: String): Visit? {
        val cleaned = cleanUrl(url) ?: return null
        return visits.firstOrNull { cleanUrl(it.url) == cleaned }
    }
    fun encode(): String = if (isEmpty) "" else trailJson.encodeToString(this)

    companion object {
        fun decode(raw: String): Trail? = raw.takeIf(String::isNotBlank)?.let { runCatching { trailJson.decodeFromString<Trail>(it) }.getOrNull() }
        /** Answers saved before 0.6 kept only their sources; they show as read pages. */
        fun ofSources(sources: List<dev.kento.data.db.Source>) = Trail(visits = sources.distinctBy { it.url }.map { Visit(it.url, it.title, read = true) })
    }
}

private val trailJson = Json { ignoreUnknownKeys = true }

/**
 * Collects a [Trail] while tools run, possibly from several parallel calls. [mark] reports how much reply text exists
 * when the first query starts.
 */
class TrailRecorder(private val mark: () -> Int = { 0 }, private val changed: (Trail) -> Unit = {}) {
    val state = MutableStateFlow(Trail())
    private val started = System.currentTimeMillis()

    private fun update(change: (Trail) -> Trail) { state.update(change); changed(state.value) }

    fun stage(label: String, plan: List<String>? = null) = update {
        it.copy(stage = label, plan = plan ?: it.plan, at = if (it.at < 0) mark() else it.at)
    }

    fun query(text: String) = update { t ->
        t.copy(queries = (t.queries + text.trim()).distinct().takeLast(40), at = if (t.at < 0) mark() else t.at)
    }

    fun found(hits: List<SearchHit>) = update { t ->
        val known = t.visits.map { it.url }.toSet()
        t.copy(visits = (t.visits + hits.distinctBy { it.url }.filter { it.url !in known }.map {
            Visit(it.url, it.title.take(200), excerpt = compact(it.excerpt, 350), published = it.date?.take(48))
        }).take(120))
    }

    fun read(url: String, title: String, excerpt: String = "", published: String? = null) = update { t ->
        val existing = t.visits.indexOfFirst { it.url == url }
        val old = t.visits.getOrNull(existing)
        val visit = Visit(url, title.ifBlank { old?.title.orEmpty() }.take(200), read = true,
            excerpt = compact(excerpt, 420).ifBlank { old?.excerpt.orEmpty() }, published = published?.take(48) ?: old?.published)
        t.copy(visits = if (existing >= 0) t.visits.toMutableList().also { it[existing] = visit } else (t.visits + visit).take(120),
            at = if (t.at < 0) mark() else t.at)
    }

    fun finish(): Trail = state.value.copy(seconds = ((System.currentTimeMillis() - started) / 1000).toInt())
}
