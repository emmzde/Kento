package dev.kento.data.net

import dev.kento.core.text.tr
import dev.kento.data.db.BillingScope
import dev.kento.data.db.RequestBilling
import dev.kento.data.log.Journal
import dev.kento.data.memory.estimatedTokens
import dev.kento.data.settings.*
import dev.kento.llm.Adapter
import dev.kento.llm.Compatibility
import dev.kento.llm.Learning
import dev.kento.llm.LlmEvent
import dev.kento.llm.LlmRequest
import dev.kento.llm.ProtocolFailure
import dev.kento.llm.declaredEngine
import dev.kento.llm.withGatewayPricing
import dev.kento.llm.endpoint
import dev.kento.llm.normalizeBaseUrl
import dev.kento.llm.ollamaDetails
import dev.kento.llm.validBaseUrl
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

fun validBase(url: String): Boolean = validBaseUrl(url)

private fun Settings.requireApproved() {
    if (needsReview) throw ProviderIssue(tr("Подтвердите восстановленное подключение в настройках"), code = "needs_review")
}

internal fun retryable(e: Throwable): Boolean = when (e) {
    is StreamCut -> true
    is ProviderIssue -> when (e.code) {
        "manual_stop", "html", "insufficient_quota", "key_expired", "invalid_key", "region", "local_spending_limit" -> false
        "manual_retry", "model_busy" -> true
        else -> e.status in setOf(429, 500, 502, 503, 504, 524, 529)
    }
    is java.net.SocketTimeoutException, is java.net.UnknownHostException, is javax.net.ssl.SSLException -> false
    is IOException -> true
    else -> false
}

internal const val MAX_RETRY_WAIT_MS = 30_000L

class ProviderNotice(val show: (String) -> Unit) : AbstractCoroutineContextElement(ProviderNotice) {
    companion object Key : CoroutineContext.Key<ProviderNotice>
}

interface ProviderHost { val api: Provider }

/** Bounded, cancellable metadata read. The same origin and proxy policy applies to all authentication schemes. */
internal suspend fun OkHttpClient.fetchJson(
    request: Request, s: Settings, p: Compatibility, catalog: Boolean = false, limit: Long = 16L * 1024 * 1024
): JsonElement = suspendCancellableCoroutine { cont ->
    val call = newCall(request)
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { cont.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            try {
                val root = response.use {
                    checkStatus(it, s, p, catalog)
                    val body = it.peekBody(limit + 1)
                    if (body.contentLength() > limit) throw ProviderIssue(tr("Неверный формат каталога моделей"))
                    val raw = body.string()
                    if (raw.trimStart().startsWith('<'))
                        throw ProviderIssue(tr("Вместо ответа API пришла веб-страница. Проверьте адрес подключения"), code = "html")
                    runCatching { wireJson.parseToJsonElement(raw) }
                        .getOrElse { throw ProviderIssue(tr("Неверный формат каталога моделей")) }
                }
                cont.resume(root)
            } catch (e: Exception) { cont.resumeWithException(e) }
        }
    })
}

class Provider(
    private val client: OkHttpClient = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build(),
    private val backoff: List<Long> = listOf(1_500L, 4_000L),
    private val base: () -> String = { REFUSELESS_URL },
    imageBase: () -> String = { OPENUNCENSORED_URL }
) {
    val images = ImageApi(client, imageBase)
    val balances = BalanceProbe(client, base, imageBase)

    private fun origin(s: Settings, adapter: Adapter): String {
        s.requireApproved()
        val address = if (s.provider == "refuseless" && s.baseUrl == REFUSELESS_URL) base() else s.baseUrl
        if (!validBase(address)) throw ProviderIssue(tr("Проверьте адрес API и протокол подключения"), code = "url")
        if (s.provider == "custom" && adapter.profile.chatPath.isBlank() && adapter.profile.modelsPath.isBlank())
            return normalizeBaseUrl(address, adapter.protocol)
        return address.trimEnd('/')
    }

    suspend fun models(s: Settings): List<ModelOption> = withContext(Dispatchers.IO) {
        // Choosing a native model route on a gateway must not change how its catalogue authenticates.
        val adapter = Adapter(s.provider, RequestHistory.catalogueProfile(s))
        val root = origin(s, adapter)
        val url = adapter.check(root)
        val http = client.forConnection(s.proxy).newBuilder().callTimeout(30, TimeUnit.SECONDS).build()
        val raw = http.fetchJson(authenticated(url, adapter, s.apiKey).build(), s, adapter.profile, catalog = true)
        val entries = try { adapter.models(raw) } catch (error: ProtocolFailure) { throw error.userIssue() }
        val p = adapter.profile
        val models = if (!adapter.native && p.pricingPath.isNotBlank()) {
            // The auxiliary public catalogue is explicitly configured. Never attach API credentials to it.
            val site = if (p.engine in setOf("oneapi", "newapi", "litellm")) root.removeSuffix("/v1") else root
            val public = Request.Builder().url(endpoint(site, p.pricingPath)).header("Accept", "application/json").build()
            try { withGatewayPricing(entries, http.fetchJson(public, s, p, catalog = true), p) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { entries }
        } else entries
        if (!adapter.native && p.autoTune) {
            RequestHistory.learnCatalogue(s, models)
            if (p.engine.isBlank()) declaredEngine(raw)?.let { RequestHistory.learn(s, "engine:$it") }
        }
        val options = models.map { entry ->
            val info = if (adapter.protocol == "ollama" && s.model == entry.id) {
                val show = authenticated(endpoint(root, "api/show"), adapter, s.apiKey).post(
                    buildJsonObject { put("model", entry.id) }.toString().toRequestBody(JSON)).build()
                try {
                    ollamaDetails(entry.id, http.fetchJson(show, s, adapter.profile, catalog = true).jsonObject)
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { entry }
            } else entry
            val option = info.option(s.provider)
            if (!adapter.native && RequestHistory.unavailable(s, entry.id)) option.copy(available = false) else option
        }
        KnowledgeBase.enrich(s, options)
    }

    /** Free catalogue check only. A generation probe is a separate, explicitly confirmed action. */
    suspend fun check(s: Settings): String {
        return try {
            val count = models(s).size
            tr("Каталог доступен. Моделей: {0}", count)
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { diagnostic(s, error) }
    }

    fun probeEstimate(s: Settings): Double? = Probe.estimate(s)

    suspend fun probe(s: Settings): String = Probe.run(s) { settings, turns, tools, choice, max, effort ->
        streamInternal(settings, turns, tools, null, choice, max, false, effort, probe = true)
    }

    fun stream(s: Settings, messages: List<Turn>, tools: JsonArray? = null,
        temperature: Double? = null, toolChoice: String? = null, maxTokens: Int? = null, chat: Boolean = false,
        effort: String? = null): Flow<Delta> =
        streamInternal(s, messages, tools, temperature, toolChoice, maxTokens, chat, effort, probe = false)

    /**
     * Retry and failover share one guard: once a successful body has started, even a partial tool call, never
     * issue the paid request again. The only exception is an explicit busy/warming refusal before any data.
     */
    private fun streamInternal(
        s: Settings, messages: List<Turn>, tools: JsonArray?, temperature: Double?, toolChoice: String?,
        maxTokens: Int?, chat: Boolean, effort: String?, probe: Boolean
    ): Flow<Delta> = flow {
        s.requireApproved()
        val kind = when {
            probe -> "probe"
            !chat -> "background"
            messages.any { it.role == "tool" } -> "tool"
            else -> "chat"
        }
        val temporary = currentCoroutineContext()[BillingScope]?.temporary == true
        val prompt = if (chat) currentCoroutineContext()[PromptProbe] else null
        val targets = if (probe) listOf(s) else (listOf(s) + RequestHistory.sort(s.fallbacks.filter { it.configured }))
            .distinctBy { it.id to it.model }
        var last: Throwable? = null
        for ((position, target) in targets.withIndex()) {
            val account = if (temporary || probe) target.copy(logRequests = false) else target
            // A fallback is opt-in, but signatures and private reasoning are still origin-bound.
            val history = if (position == 0) messages else messages.map { turn ->
                turn.copy(reasoning = "", replay = "", calls = turn.calls.map { it.copy(native = null) })
            }
            val estimated = estimateRequest(history, tools)
            val request = canonical(account, history, tools, temperature, toolChoice, maxTokens, chat, effort)
            val initialProfile = RequestHistory.effective(account)
            var profile = initialProfile
            var correction: String? = null
            var attempt = 0
            while (true) {
                val adapter = Adapter(account.provider, profile)
                val sent = AtomicBoolean(false)
                val started = System.nanoTime()
                var received = false
                var reported: Reported? = null
                var written = 0L
                var firstMs = -1L
                var ok = false
                var failure: Throwable? = null
                val observations = mutableListOf<String>()
                val log = if (account.logRequests) RequestCapture(account) else null
                val reservation = RequestBilling.before(account, estimated, request.params.output ?: account.maxTokens(), kind)
                try {
                    once(account, request, adapter, sent, observations, log).collect { delta ->
                        received = true
                        if (delta.usage != null) reported = delta.usage
                        written += delta.text.length + (delta.tool?.arguments?.length ?: 0)
                        if (firstMs < 0 && (delta.text.isNotEmpty() || delta.tool != null))
                            firstMs = (System.nanoTime() - started) / 1_000_000
                        // The message owner must be known before a thought, tool signature or answer escapes.
                        if (prompt != null) prompt.actual = account
                        if (position == 0 || prompt != null || delta.replay.isEmpty()) emit(delta)
                    }
                    reported?.let { prompt?.offer(it.input) }
                    ok = true
                } catch (error: Throwable) {
                    failure = error
                    if (error is CancellationException || error !is Exception) throw error
                } finally {
                    val usage = if (ok || received) priced(reported, account.option(), estimated.toLong(), (written + 3) / 4)
                        else Usage()
                    if (usage.requests > 0) meter()?.add(usage)
                    withContext(NonCancellable) { RequestBilling.report(account, usage, kind, reservation) }
                    val code = (failure as? ProviderIssue)?.code ?: failure?.javaClass?.simpleName.orEmpty()
                    if (ok) correction?.let(observations::add)
                    if (!temporary && failure !is CancellationException) {
                        RequestHistory.record(account, ok, code, firstMs, (System.nanoTime() - started) / 1_000_000,
                            usage.output, log?.toString().orEmpty(), observations,
                            usage.cost.takeIf { usage.requests > 0 && usage.unpriced == 0 && usage.guessed == 0 })
                    }
                }
                if (ok) return@flow
                val error = requireNotNull(failure)
                last = error
                val issue = error as? ProviderIssue
                if (received || sent.get() || probe) throw error
                val rule = issue?.correction
                if (rule != null && correction == null && !adapter.native) {
                    val learned = Learning.apply(initialProfile, listOf(rule))
                    if (learned != profile && Adapter(account.provider, learned).payload(request) != adapter.payload(request)) {
                        profile = learned
                        correction = rule
                        continue
                    }
                }
                if (correction != null) throw error
                if (position < targets.lastIndex && (retryable(error) || issue?.code == "no_channel")) break
                if (attempt >= backoff.size || !retryable(error)) throw error
                val wait = issue?.retryAfterMs?.coerceAtMost(MAX_RETRY_WAIT_MS) ?: backoff[attempt]
                if (issue?.code == "model_warming" || issue?.code == "model_busy" || wait > 5_000)
                    currentCoroutineContext()[ProviderNotice]?.show(waitReason(issue?.code))
                if (!temporary) Journal.note("retry", tr("Повтор {0} после: ", attempt + 1) + friendlyError(error))
                delay(wait)
                attempt++
            }
        }
        throw requireNotNull(last)
    }

    private fun once(
        s: Settings, request: LlmRequest, adapter: Adapter, sent: AtomicBoolean,
        observations: MutableList<String>, log: RequestCapture?
    ): Flow<Delta> = callbackFlow {
        val url = adapter.target(origin(s, adapter), request.model)
        val raw = adapter.payload(request).toString()
        log?.request(raw)
        val wire = authenticated(url, adapter, s.apiKey)
            .header("Accept", when {
                !adapter.profile.stream -> "application/json"
                adapter.protocol == "ollama" -> "application/x-ndjson"
                else -> "text/event-stream"
            })
            .header("Accept-Encoding", "identity").header("Cache-Control", "no-cache")
            .post(raw.toRequestBody(JSON)).build()
        val http = client.forConnection(s.proxy).newBuilder()
            .readTimeout(adapter.profile.timeoutSeconds.toLong(), TimeUnit.SECONDS).build()
        val call = http.newCall(wire)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { close(e) }
            override fun onResponse(call: Call, response: Response) {
                var productive = false
                try {
                    response.use {
                        checkStatus(it, s, adapter.profile)
                        val source = requireNotNull(it.body).source()
                        if (source.request(1)) sent.set(true)
                        adapter.stream(request, source) { event ->
                            if (event is LlmEvent.Observation) observations += event.field + ":" + event.value
                            val delta = event.delta() ?: return@stream
                            productive = true
                            log?.response(delta)
                            if (trySendBlocking(delta).isFailure) throw IOException(tr("Поток закрыт"))
                        }
                    }
                    close()
                } catch (e: ProtocolFailure) {
                    if (!productive && e.code in setOf("model_busy", "model_warming")) sent.set(false)
                    close(e.userIssue(s::redact))
                } catch (e: Exception) { close(e) }
            }
        })
        awaitClose { call.cancel() }
    }

    private companion object { val JSON = "application/json".toMediaType() }
}

private fun estimateRequest(messages: List<Turn>, tools: JsonArray?): Int {
    var estimate = estimatedTokens(messages).toLong() + (tools?.toString()?.length ?: 0) / 3
    messages.forEach { t ->
        estimate += t.files.sumOf { it.length.toLong() / 4 }
        estimate += t.calls.sumOf { it.arguments.length.toLong() / 3 }
    }
    return estimate.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
}

internal fun authorize(request: Request.Builder, key: String) {
    val token = key.trim().takeIf(String::isNotEmpty) ?: return
    request.header("Authorization", "Bearer $token")
}

fun diagnostic(s: Settings, e: Throwable): String = when {
    e is ProviderIssue -> s.redact(e.message.orEmpty())
    e is javax.net.ssl.SSLException -> tr("Ошибка TLS. Проверьте сертификат и адрес сервера")
    s.proxy != null && e is IOException -> tr("Прокси не отвечает")
    e is java.net.UnknownHostException -> tr("Не найден адрес сервера. Проверьте домен и DNS")
    e is java.net.ConnectException -> tr("Сервер не отвечает. Проверьте адрес и порт")
    else -> friendlyError(e)
}

fun friendlyError(e: Throwable): String = when (e) {
    is ProviderIssue -> e.message.orEmpty()
    is java.net.SocketTimeoutException -> tr("Провайдер не ответил вовремя")
    is IOException -> tr("Не удалось подключиться. Проверьте сеть")
    else -> tr("Не удалось обработать данные. Проверьте настройки подключения")
}
