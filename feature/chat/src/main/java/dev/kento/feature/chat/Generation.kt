package dev.kento.feature.chat

import dev.kento.core.text.tr
import dev.kento.data.net.imageRateSource

import android.os.SystemClock
import dev.kento.data.web.Research
import dev.kento.data.memory.ChatContext
import dev.kento.data.memory.historyReplay
import dev.kento.data.memory.ToolNames
import dev.kento.data.memory.WebSearch
import dev.kento.data.media.IMAGE_LIMIT
import dev.kento.data.media.seesImages
import dev.kento.data.tools.ChatTool
import dev.kento.data.tools.ToolLoop
import dev.kento.data.tools.ToolSession
import dev.kento.data.tools.ToolQuestions
import dev.kento.data.tools.ToolPermission
import dev.kento.data.tools.chatTools
import dev.kento.data.db.ChatDao
import dev.kento.data.db.BillingScope
import dev.kento.data.db.RequestBilling
import dev.kento.data.net.Provider
import dev.kento.data.net.friendlyError
import dev.kento.data.settings.ProfileBook
import dev.kento.data.settings.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray

data class DraftReply(val id: Long, val text: String, val thoughts: String)
/** The research of reply [id] while it is being written. */
data class LiveTrail(val id: Long, val trail: dev.kento.data.web.Trail)

internal class Generation(private val chats: ChatDao, private val api: Provider, private val contextBuilder: ChatContext,
    private val research: Research, private val media: dev.kento.data.media.LocalMedia, private val scheduleMemory: () -> Unit,
    /** Outlives a stopped reply, so the chat still gets its name. */
    private val background: CoroutineScope, private val nameChat: suspend (Settings, String) -> String?,
    val budget: BudgetGate = BudgetGate()) {
    /** Peers have independent progress, checkpoints, search cancellation and stream state. */
    fun peer() = Generation(chats, api, contextBuilder, research, media, scheduleMemory, background, nameChat, budget)
    private val attachments = dev.kento.data.media.MediaRequest(media)
    private val loop = ToolLoop(api)
    val live = MutableStateFlow<DraftReply?>(null)

    val progress = MutableStateFlow("")
    /** The web research of the reply being written, for the "searching N sites" line. */
    val trail = MutableStateFlow<LiveTrail?>(null)
    /** Set by "skip": the running searches stop and the model answers with what it has. */
    val skip = MutableStateFlow(false)

    suspend fun image(chat: String, input: String, endpoint: dev.kento.data.settings.ImageEndpoint,
        model: dev.kento.data.net.ImageModel, retry: Long?, recorded: () -> Unit = {}) {
        val account = endpoint.connectionId.ifBlank { endpoint.provider }
        val temporary = chats.conversation(chat)?.temporary == true
        val reply = withContext(NonCancellable) {
            if (retry == null) chats.start(chat, input, model.id, imageGeneration = true, connectionId = account).also { recorded() }
            else checkNotNull(chats.retryBranch(chat, retry, model.id, account))
        }
        try { withContext(BillingScope(chat, reply, temporary = temporary, authorize = budget::authorize)) {
            val refs = media.dao.sent(chats.promptFor(chat, reply).id).map {
                if (!it.mime.startsWith("image/")) throw dev.kento.data.net.ProviderIssue(tr("Для референса выберите изображение"))
                dev.kento.data.net.ImageReference(media.file(it), it.mime)
            }
            val listed = model.priceUsd?.let { it + (model.priceInputUsd ?: 0.0) * refs.size }
            val reservation = RequestBilling.reserveMedia(listed)
            try {
                media.storeGenerated(chat, reply) { file ->
                    api.images.create(endpoint, model, input, refs, file) { usage ->
                        withContext(NonCancellable) {
                            RequestBilling.media(account, model.id, "image", usage, reservation = reservation,
                                estimateSource = endpoint.imageRateSource(model.id))
                            chats.addUsage(reply, usage)
                        }
                    }
                }
            } finally { RequestBilling.cancel(reservation) }
        } } catch (e: CancellationException) {
            withContext(NonCancellable) { chats.endActive(reply, "stopped") }
            throw e
        } catch (e: Exception) {
            if (!temporary) dev.kento.data.log.Journal.note("image", "${model.id}: " + friendlyError(e), e.takeUnless { it is dev.kento.data.net.ProviderIssue })
            chats.endActive(reply, "failed", friendlyError(e))
        }
    }

    /**
     * One reply. Web search, memory and attachment tools travel with the request and the model decides when to use
     * them. The declared set depends only on settings and on whether the chat has attachments, never on the turn, so
     * the request prefix stays cached; what the turn allows is the web_search field of the runtime context:
     * "required" with [search] (the composer's globe), "disabled" when the model may not search on its own.
     */
    suspend fun run(chatId: String, input: String, s: Settings, book: ProfileBook, search: Boolean, retry: Long? = null,
        store: dev.kento.data.settings.SettingsStore? = null, deep: dev.kento.data.web.ResearchPlan? = null,
        preparedReply: Long? = null, comparing: Boolean = false, assistantId: String = book.activeAssistantId,
        recorded: () -> Unit = {}) {
        val timer = ReplyTimer()
        val chat = chats.conversation(chatId)
        val temporary = chat?.temporary == true
        val policy = dev.kento.data.memory.MemoryPolicy(book)
        val memory = book.memory.copy(enabled = policy.allowed(chat, assistantId))
        val id = withContext(NonCancellable) {
            when {
                preparedReply != null -> preparedReply.also {
                    if (!comparing) check(chats.activateEdit(chatId, it) == 1)
                }
                retry != null -> checkNotNull(chats.retryBranch(chatId, retry, s.model, s.id))
                else -> chats.start(chatId, input, s.model, connectionId = s.id, assistantId = assistantId).also { recorded() }
            }
        }
        // Named once the first reply is done: never competes with it on providers that allow one request at a time.
        val fresh = !temporary && preparedReply == null && retry == null && input.isNotBlank() && chat?.leafId == null
        var replay = ""
        val answer = StringBuilder()
        val thoughts = StringBuilder()
        var state = "done"
        var issue = ""
        val meter = dev.kento.data.net.UsageMeter()
        val session = ToolSession(book.tools, chatId, id, ToolQuestions::ask, remember = { name ->
            store?.updateBook { current ->
                if (current.tools.permissions[name] == ToolPermission.Deny) current else
                    current.copy(tools = current.tools.copy(permissions = current.tools.permissions + (name to ToolPermission.Allow)))
            }
        }, stillEnabled = { tool ->
            val current = store?.profiles?.first() ?: book
            val latest = current.tools
            val active = current.forChat(s.id, s.model, assistantId.ifBlank { "kento" })
            val permission = latest.permission(tool.name, tool.writes)
            permission != ToolPermission.Deny && tool.name !in active.disabledTools &&
                (permission != ToolPermission.Ask || book.tools.permission(tool.name, tool.writes) != ToolPermission.Allow) &&
                (!tool.name.startsWith("mcp_") || latest.servers == book.tools.servers) &&
                (tool.source != "imported skill" || active.skillIds == s.skillIds && latest.skills == book.tools.skills)
        })
        // The provider's count of the first request against Kento's estimate of it; see Message.promptTokens.
        val probe = dev.kento.data.net.PromptProbe()
        var estimate = 0
        skip.value = false
        live.value = null
        // The model decides when it knows enough; only a runaway research is stopped, five minutes after the first
        // query, the same way as "skip" (the model then answers with what it found). Tokens are capped separately by
        // the reading budget of WebTools.
        val fuse = java.util.concurrent.atomic.AtomicBoolean(false)
        var fuseJob: kotlinx.coroutines.Job? = null
        val recorder = dev.kento.data.web.TrailRecorder({ answer.length }) {
            trail.value = LiveTrail(id, it)
            if (fuse.compareAndSet(false, true)) fuseJob = background.launch { kotlinx.coroutines.delay(5 * 60_000L); skip.value = true }
        }
        // A busy or cold model is waited for by the provider client; the status line says so meanwhile.
        var waiting: String? = null
        val notice = dev.kento.data.net.ProviderNotice { waiting = it; progress.value = it }
        try { withContext(meter + notice + probe + BillingScope(chatId, id, temporary = temporary, authorize = budget::authorize)) {
            val promptId = chats.promptFor(chatId, id).id
            val recent = chats.context(chatId).filter { it.id <= promptId }
            val latest = recent.first()
            check(latest.id == promptId)
            val rows = media.dao.sent(latest.id)
            val batch = if (rows.isEmpty()) null else attachments.prepare(s, rows) { progress.value = it }
            val prior = if (batch == null && recent.getOrNull(1)?.role == "assistant") {
                val prompt = recent.getOrNull(2)?.takeIf { it.role == "user" }
                prompt?.let { message ->
                    val files = media.dao.sent(message.id)
                    if (files.isEmpty()) null else message.id to attachments.prepare(s, files) { progress.value = it }
                }
            } else null
            val native = ToolLoop.supports(s)
            val flag = WebSearch.of(search, book.web.modelDecides)
            // Declared even when this message may not search: the tool refuses then, and the prefix stays the same.
            val peek = if (book.tools.permission(ToolNames.READ, false) == ToolPermission.Allow &&
                ToolNames.READ !in s.disabledTools) 3 else 0
            val web = research.tools(deep?.freeSearch(book.web) ?: book.web, s, recorder, allowed = flag.allowed, peek = peek)
            // From the chat's first sent attachment on, the whole attachment set is declared and stays.
            val path = chats.pathIds(chatId).filter { it <= promptId }.toHashSet()
            val sent = media.dao.observe(chatId).first().filter { it.messageId in path }
            // Pictures of the messages in the request; image_edit adds its own only up to IMAGE_LIMIT.
            var images = 0
            var tools = if (!native && deep == null) emptyList() else chatTools(s, book.tools, buildList<ChatTool> {
                addAll(web.all())
                if (memory.enabled) addAll(contextBuilder.memoryTools(chatId, policy))
                if (sent.isNotEmpty()) addAll(attachments.tools(sent, s.seesImages() != false) { IMAGE_LIMIT - images })
            })
            suspend fun context(withTools: Boolean): List<dev.kento.data.net.Turn> {
                val names = if (withTools) tools.map { it.name }.toSet() else emptySet()
                val bytes = if (withTools && tools.isNotEmpty()) JsonArray(tools.map { it.schema }).toString().toByteArray().size else 0
                // Schemas are plain ASCII JSON: about a third of their bytes in tokens, still a safe overestimate.
                val prepared = contextBuilder.prepare(chatId, s, media = batch, previousMedia = prior,
                    memorySettings = memory, tools = names, toolBytes = bytes / 3, through = promptId,
                    web = flag.takeIf { ToolNames.SEARCH in names },
                    files = if (names.any { it == "read_media_queue" }) sent else emptyList(),
                    compressing = { progress.value = tr("Сжимаю историю чата…") })
                if (progress.value == tr("Сжимаю историю чата…")) progress.value = ""
                images = prepared.turns.sumOf { it.images.size }
                // Images are counted as a flat guess; such a request would mislead the token scale of the chat.
                estimate = if (images > 0 || prepared.turns.any { it.files.isNotEmpty() }) 0 else prepared.estimate
                return prepared.turns
            }
            val turns = if (deep != null) emptyList() else if (tools.isNotEmpty()) try { context(withTools = true) } catch (e: dev.kento.data.net.ProviderIssue) {
                // A message that only fits without tool schemas and rules still gets sent, as a plain request.
                tools = emptyList()
                context(withTools = false)
            } else context(withTools = false)
            val status: (String) -> Unit = {
                progress.value = it
                // Tools start once the model stops writing: the words that came within the last redraw interval
                // would otherwise wait on screen for the whole search.
                live.value = DraftReply(id, answer.toString(), thoughts.toString())
            }
            var lastDraw = 0L
            var lastWrite = SystemClock.elapsedRealtime()
            val stream = if (deep != null) dev.kento.data.web.DeepResearch(api).stream(
                s, input, deep, tools, session, recorder, web, skip, status
            ) else if (tools.isNotEmpty()) loop.stream(s, turns, tools, status, skip = skip, session = session, fallback = {
                // The provider refused tool declarations: the same question as a plain request.
                flow { emitAll(api.stream(s, context(withTools = false), chat = true)) }
            }) else api.stream(s, turns, chat = true)
            stream.collect { delta ->
                // The model answered after a wait: the "starting" line goes away with the first piece.
                if (waiting != null && progress.value == waiting) { progress.value = ""; waiting = null }
                if (delta.replay.isNotBlank()) replay = delta.replay
                if (delta.text.isEmpty()) return@collect
                timer.visible()
                (if (delta.thinking) thoughts else answer).append(delta.text)
                val now = SystemClock.elapsedRealtime()
                // Long replies redraw less often, so the screen stays smooth while they grow.
                if (now - lastDraw >= (if (answer.length + thoughts.length < 4_000) 48 else 110)) {
                    live.value = DraftReply(id, answer.toString(), thoughts.toString())
                    lastDraw = now
                }
                if (now - lastWrite >= 1200) {
                    chats.checkpoint(id, answer.toString(), thoughts.toString(), "active")
                    lastWrite = now
                }
            }
            if (answer.isBlank()) {
                state = "failed"
                issue = tr("Модель не вернула текст ответа")
            }
            if (deep == null && recorder.state.value.visits.isNotEmpty()) {
                val checked = web.verifyReport(answer.toString())
                if (checked != answer.toString()) answer.clear().append(checked)
            }
            web.sources(answer.toString()).takeIf { it.isNotEmpty() }?.let {
                chats.setSources(id, dev.kento.data.db.encodeSources(it))
            }
        } } catch (e: CancellationException) {
            state = "stopped"
            throw e
        } catch (e: Exception) {
            state = "failed"
            issue = friendlyError(e)
            if (!temporary) dev.kento.data.log.Journal.note("chat", "${s.model}: $issue",
                e.takeUnless { it is dev.kento.data.net.ProviderIssue })
        } finally {
            withContext(NonCancellable) {
                fuseJob?.cancel()
                // Debug diagnostics are counts only. Queries, source URLs and replies can contain private material.
                if (!temporary && android.util.Log.isLoggable("KentoSearch", android.util.Log.DEBUG)) recorder.finish().let { t ->
                    val u = meter.value
                    android.util.Log.d("KentoSearch", "reply $state in ${t.seconds}s, ${u.requests} requests, in ${u.input} " +
                        "(cached ${u.cached}) out ${u.output}, searches ${t.queries.size}, sites ${t.sites.size}, read ${t.read.size}")
                }
                // The final text first, so the last words never wait for the database to report the finished row.
                live.value = DraftReply(id, answer.toString(), thoughts.toString())
                val actual = probe.actual ?: s
                chats.metrics(id, timer.ttftMs, timer.elapsed(), actual.option()?.contextLength ?: 0,
                    actual.historyReplay(replay), actual.id, actual.model)
                chats.checkpoint(id, answer.toString().trim(), thoughts.toString(), state, issue)
                recorder.finish().takeUnless { it.isEmpty }?.let { chats.setResearch(id, it.encode()) }
                session.encodedLog().takeIf(String::isNotBlank)?.let { chats.setToolLog(id, it) }
                runCatching { chats.addUsage(id, meter.value) }
                if (estimate > 0 || probe.tokens != null)
                    runCatching { chats.setPrompt(id, probe.tokens?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0, estimate) }
                // The draft stays until the next reply: the row ignores it once Room reports it finished, and clearing it
                // here showed the last saved checkpoint (up to a second older) for a frame, so the text shrank and grew.
                trail.value = null
                progress.value = ""
                if (memory.enabled && memory.background) scheduleMemory()
                // A chat that just outgrew its history budget gets its summary now, not when the next message waits.
                if (state == "done" && !temporary && !comparing) background.launch(Dispatchers.IO) {
                    val folding = dev.kento.data.net.UsageMeter()
                    withContext(folding + BillingScope(chatId, id, "summary")) { runCatching { contextBuilder.compressAhead(chatId, s) } }
                    runCatching { chats.addUsage(id, folding.value) }
                }
                // The title request is part of what this chat cost, so it lands on the first reply.
                if (fresh && state == "done") background.launch(Dispatchers.IO) {
                    val titles = dev.kento.data.net.UsageMeter()
                    withContext(titles + BillingScope(chatId, id, "title")) { nameChat(s, input) }?.let { chats.rename(chatId, it) }
                    runCatching { chats.addUsage(id, titles.value) }
                }
            }
        }
    }
}
