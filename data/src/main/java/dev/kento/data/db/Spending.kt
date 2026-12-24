package dev.kento.data.db

import androidx.room.*
import dev.kento.core.text.tr
import dev.kento.data.net.ProviderIssue
import dev.kento.data.net.Usage
import dev.kento.data.settings.Settings
import dev.kento.data.settings.SettingsStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Intentionally independent of the chat: deleting a conversation must not reset a spending limit. */
@Serializable
@Entity(tableName = "usage_ledger", indices = [Index("chatId"), Index("at")])
data class UsageEntry(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val at: Long = System.currentTimeMillis(),
    val connectionId: String,
    val modelId: String,
    val chatId: String = "",
    val messageId: Long? = null,
    val kind: String,
    val usage: String,
    val priceSource: String
) {
    @get:Ignore val amount: Usage get() = Usage.decode(usage)
}

@Dao
interface LedgerDao {
    @Query("SELECT * FROM usage_ledger ORDER BY at DESC")
    fun observe(): Flow<List<UsageEntry>>
    @Query("SELECT * FROM usage_ledger ORDER BY at DESC")
    suspend fun all(): List<UsageEntry>
    @Query("SELECT * FROM usage_ledger WHERE at>=:since ORDER BY at DESC")
    suspend fun since(since: Long): List<UsageEntry>
    @Query("SELECT * FROM usage_ledger WHERE chatId=:chat ORDER BY at")
    suspend fun forChat(chat: String): List<UsageEntry>
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addAll(rows: List<UsageEntry>)
}

@Serializable
data class SpendingLimits(val dayUsd: Double = 0.0, val monthUsd: Double = 0.0, val strict: Boolean = false) {
    val enabled get() = dayUsd > 0 || monthUsd > 0
}

/** Local calendar boundaries, not rolling 24-hour windows. Both DST transitions are intentional. */
data class SpendingPeriod(val day: Long, val month: Long) {
    companion object {
        fun of(now: Long, zone: ZoneId = ZoneId.systemDefault()): SpendingPeriod {
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            return SpendingPeriod(today.atStartOfDay(zone).toInstant().toEpochMilli(),
                today.withDayOfMonth(1).atStartOfDay(zone).toInstant().toEpochMilli())
        }
    }
}

data class SpendingStatus(val fraction: Double, val daily: Boolean, val unknown: Boolean, val strict: Boolean) {
    val blocked: Boolean get() = fraction >= 1 || (unknown && strict)
    val warn: Boolean get() = fraction >= .8 || unknown
    val overrideAllowed: Boolean get() = blocked && !strict

    fun reason(): String = when {
        unknown && strict -> tr("Строгий лимит: цена запроса неизвестна.")
        blocked && daily -> tr("Запрос может превысить дневной лимит.")
        blocked -> tr("Запрос может превысить месячный лимит.")
        unknown -> tr("Цена запроса неизвестна. Проверьте лимиты у провайдера.")
        daily -> tr("Израсходовано не менее 80% дневного лимита.")
        else -> tr("Израсходовано не менее 80% месячного лимита.")
    }
}

fun SpendingLimits.evaluate(entries: List<UsageEntry>, estimate: Double? = 0.0, pending: Double = 0.0,
    now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): SpendingStatus {
    val period = SpendingPeriod.of(now, zone)
    var month = pending + (estimate ?: 0.0)
    var day = month
    for (entry in entries) {
        if (entry.at !in period.month..now) continue
        val amount = entry.amount.cost.takeIf { it.isFinite() && it > 0 } ?: continue
        month += amount
        if (entry.at >= period.day) day += amount
    }
    val daily = if (dayUsd > 0) day / dayUsd else 0.0
    val monthly = if (monthUsd > 0) month / monthUsd else 0.0
    return SpendingStatus(maxOf(daily, monthly), daily >= monthly, enabled && estimate == null, strict)
}

/** What a ledger row paid for ([UsageEntry.kind]) in the words of the interface; null for a kind of a newer version. */
fun spendingKind(kind: String): String? = when (kind) {
    "chat" -> tr("Чат")
    "tool" -> tr("Раунд инструментов")
    "background" -> tr("Фоновая модель")
    "title" -> tr("Название чата")
    "summary" -> tr("Сводка")
    "facts" -> tr("Память")
    "probe" -> tr("Проверка модели")
    "image" -> tr("Изображения")
    WEB_SEARCH_KIND -> tr("Веб-поиск")
    "stt" -> tr("Распознавание речи")
    "tts" -> tr("Озвучка")
    "voice" -> tr("Голосовой режим")
    else -> null
}

/** Paid search engines are not connections: their rows carry [WEB_CONNECTION] and the engine in place of a model. */
const val WEB_CONNECTION = "web"
internal const val WEB_SEARCH_KIND = "search"

data class SpendingSummary(
    val total: Usage = Usage(),
    val groups: List<Pair<String, Usage>> = emptyList(),
    val status: SpendingStatus? = null
)

/** The page and exports can slice a ledger without changing the global caps or mixing exact and estimated money. */
fun summarizeSpending(rows: List<UsageEntry>, limits: SpendingLimits, now: Long, range: String, group: String,
    zone: ZoneId = ZoneId.systemDefault()): SpendingSummary {
    val period = SpendingPeriod.of(now, zone)
    val start = when (range) { "day" -> period.day; "month" -> period.month; else -> 0L }
    val groups = mutableMapOf<String, Usage>()
    var total = Usage()
    for (row in rows) {
        if (row.at !in start..now) continue
        val value = row.amount
        total += value
        val key = when (group) {
            "model" -> row.modelId
            "chat" -> row.chatId
            "kind" -> row.kind
            else -> row.connectionId
        }
        groups[key] = (groups[key] ?: Usage()) + value
    }
    return SpendingSummary(total, groups.toList().sortedByDescending { it.second.cost },
        limits.evaluate(rows, now = now, zone = zone))
}

internal fun projectedCost(s: Settings, input: Int, output: Int): Double? {
    if (s.provider == "ollama") return 0.0
    val model = s.option() ?: return null
    val rates = model.longContext?.takeIf { input > it.threshold }
    val normal = rates?.priceIn ?: model.priceIn ?: return null
    val a = maxOf(normal, rates?.priceCacheWrite ?: model.priceCacheWrite ?: normal, rates?.priceCached ?: model.priceCached ?: normal)
    val b = rates?.priceOut ?: model.priceOut ?: return null
    val fixed = model.pricePerRequest ?: 0.0
    if (!a.isFinite() || !b.isFinite() || a < 0 || b < 0 || !fixed.isFinite() || fixed < 0) return null
    return (fixed + (input.coerceAtLeast(0) * a + output.coerceAtLeast(0) * b) / 1_000_000.0).takeIf { it.isFinite() }
}

/** Passed through coroutine context rather than process-wide state: parallel comparisons stay attributed. */
class BillingScope(
    val chatId: String,
    val replyId: Long? = null,
    val category: String? = null,
    val temporary: Boolean = false,
    val authorize: (suspend (SpendingStatus) -> Boolean)? = null
) : AbstractCoroutineContextElement(BillingScope) {
    companion object Key : CoroutineContext.Key<BillingScope>
}

/**
 * Every wire request reserves its own worst-case price. The lock covers the read + reservation, never network
 * I/O or an approval dialog. A parallel model therefore sees the other outstanding replies against its limit.
 */
object RequestBilling {
    private data class Backend(val ledger: LedgerDao, val chats: ChatDao, val settings: SettingsStore)
    @Volatile private var backend: Backend? = null
    private val mutex = Mutex()
    private val pending = mutableMapOf<Long, Double>()
    private var sequence = 0L

    fun install(database: KentoDb, settings: SettingsStore) { backend = Backend(database.ledger(), database.chats(), settings) }

    private suspend fun reserve(price: Double?, mayAsk: Boolean, commit: Boolean): Long {
        val source = backend ?: return 0L
        val scope = currentCoroutineContext()[BillingScope]
        var approved = false
        while (true) {
            val decision = mutex.withLock {
                val limits = source.settings.profiles.first().limits
                if (!limits.enabled) return 0L
                val now = System.currentTimeMillis()
                val rows = source.ledger.since(SpendingPeriod.of(now).month)
                val status = limits.evaluate(rows, price, pending.values.sum(), now)
                if (!status.blocked || approved && status.overrideAllowed) {
                    if (!commit || price == null) return 0L
                    val id = ++sequence
                    pending[id] = price
                    return id
                }
                status
            }
            // One explicit approval buys this call only. Even tool rounds and background jobs are separate.
            if (!mayAsk || !decision.overrideAllowed || scope?.authorize?.invoke(decision) != true)
                throw ProviderIssue(decision.reason(), 402, code = "local_spending_limit")
            approved = true
        }
    }

    suspend fun before(s: Settings, estimatedInput: Int, maxOutput: Int, kind: String): Long =
        reserve(projectedCost(s, estimatedInput, maxOutput), kind != "background", commit = true)

    suspend fun report(s: Settings, usage: Usage, kind: String, reservation: Long = 0L) {
        val priceSource = when {
            usage.precise -> "provider"
            usage.unpriced > 0 -> "unknown"
            s.model in s.overrides -> "manual"
            else -> s.option()?.sources?.get("price")?.takeIf(String::isNotBlank)
                ?: s.option()?.source?.takeIf(String::isNotBlank) ?: "catalog"
        }
        store(s.id, s.model, kind, usage, priceSource, "", reservation)
    }

    suspend fun cancel(reservation: Long) {
        if (reservation != 0L) withContext(NonCancellable) { mutex.withLock { pending.remove(reservation) } }
    }

    suspend fun checkMedia(estimateUsd: Double?) {
        reserve(estimateUsd?.takeIf { it.isFinite() && it >= 0 }, mayAsk = true, commit = false)
    }

    suspend fun reserveMedia(estimateUsd: Double?): Long =
        reserve(estimateUsd?.takeIf { it.isFinite() && it >= 0 }, mayAsk = true, commit = true)

    suspend fun media(connectionId: String, modelId: String, kind: String, usage: Usage, chatId: String = "",
        reservation: Long = 0L, estimateSource: String = "catalog") {
        store(connectionId, modelId, kind, usage, when {
            usage.precise -> "provider"
            usage.unpriced > 0 -> "unknown"
            else -> estimateSource
        }, chatId, reservation)
    }

    private suspend fun store(connection: String, model: String, kind: String, usage: Usage, source: String,
        chatId: String, reservation: Long) {
        val scope = currentCoroutineContext()[BillingScope]
        withContext(NonCancellable) {
            mutex.withLock {
                try {
                    if (usage.requests > 0) {
                        val sink = backend ?: return@withLock
                        // Standalone microphone/TTS requests can finish after we leave a private conversation.
                        // In that case the explicit id is no longer resolvable: charge it without linking it.
                        val anonymous = scope?.temporary == true ||
                            (chatId.isNotBlank() && sink.chats.conversation(chatId)?.temporary != false)
                        val row = UsageEntry(connectionId = connection, modelId = model,
                            chatId = if (anonymous) "" else chatId.ifBlank { scope?.chatId.orEmpty() },
                            messageId = if (anonymous) null else scope?.replyId,
                            kind = scope?.category ?: kind, usage = usage.encode(), priceSource = source)
                        sink.ledger.addAll(listOf(row))
                    }
                } finally { pending.remove(reservation) }
            }
        }
    }
}
