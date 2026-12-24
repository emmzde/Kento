package dev.kento.feature.chat

import dev.kento.core.text.tr

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.kento.data.db.ChatDao
import dev.kento.data.db.Message
import dev.kento.data.db.Conversation
import dev.kento.data.db.Branches
import dev.kento.data.db.evaluate
import dev.kento.data.net.Provider
import dev.kento.data.net.ImageModel
import dev.kento.data.net.friendlyError
import dev.kento.data.net.chatEligible
import dev.kento.data.settings.Settings
import dev.kento.data.settings.SettingsStore
import dev.kento.data.settings.ProfileBook
import dev.kento.data.settings.ModelRef
import dev.kento.data.settings.ImageEndpoint
import dev.kento.data.settings.displayName
import dev.kento.data.settings.put
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** The spending sheet: the chat in total and per model. */
data class Spending(val total: dev.kento.data.net.Usage, val byModel: Map<String, dev.kento.data.net.Usage>)
/** What is left on the Refuseless key and, when pictures are set up, on the OpenUncensored key. */
data class Balances(val text: dev.kento.data.net.Balance?, val images: dev.kento.data.net.Balance?, val imagesConfigured: Boolean,
    val textLabel: String = "—", val imageLabel: String = "—")

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val db: ChatDao,
    private val store: SettingsStore,
    private val api: Provider,
    private val saved: SavedStateHandle,
    val voice: ChatDictation, val media: dev.kento.data.media.LocalMedia,
    recovery: Deferred<Unit>, context: dev.kento.data.memory.ChatContext, research: dev.kento.data.web.Research, scheduleMemory: () -> Unit,
    /** Names a new chat from its first message; null keeps the first-line title. */
    nameChat: suspend (Settings, String) -> String? = dev.kento.data.memory.ChatTitles(api)::suggest,
    /** The app-wide engine: replies keep running after this screen goes away. Null keeps them in this ViewModel. */
    private val engine: ChatEngine? = null
): ViewModel() {
    private val generation = engine?.generation ?: Generation(db, api, context, research, media, scheduleMemory, viewModelScope, nameChat)
    val live: StateFlow<DraftReply?> = generation.live
    val problem = MutableStateFlow<String?>(null)
    val activeId = saved.getStateFlow("activeId", "")
    val book: StateFlow<ProfileBook?> = store.profiles.catch { problem.value = tr("Не удалось открыть защищённые настройки") }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val conversation: StateFlow<Conversation?> = activeId.flatMapLatest { id ->
        db.observeChat(id).onStart { emit(null) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    // Persist a change of model / assistant / branch before a send in the same UI frame can read its destination.
    // Never hold this across a provider request. In particular, a previous chat cannot supply credentials here.
    private val selections = Mutex()

    private fun assistantFor(snapshot: ProfileBook, row: Conversation?): String =
        if (row == null || row.leafId == null && row.connectionId.isBlank() && row.assistantId.isBlank())
            snapshot.activeAssistantId else row.assistantId

    private fun resolve(snapshot: ProfileBook, row: Conversation?): Settings = snapshot.forChat(
        row?.connectionId.orEmpty(), row?.modelId.orEmpty(), assistantFor(snapshot, row).ifBlank { "kento" })

    val assistantId = combine(book, conversation) { b, row ->
        if (b == null) "" else assistantFor(b, row)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val settings: StateFlow<Settings?> = activeId.flatMapLatest { id ->
        combine(book, db.observeChat(id)) { b, row ->
            b?.let { resolve(it, row) }
        }.onStart { emit(null) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val sending = engine?.sending ?: MutableStateFlow(false)
    // At rest, keep full Room invalidation: adding or removing an unselected sibling can leave the
    // active leaf unchanged. While generating, structural edits are blocked and each new turn/fork
    // touches chats. Avoid rescanning the entire graph on every text-only messages checkpoint.
    // The unconditional nodes subscription resumes with a fresh snapshot after Stop or completion.
    internal val choices = combine(activeId, sending) { id, generating -> id to generating }
        .flatMapLatest { (id, generating) ->
            if (generating) db.observeChat(id).mapLatest { db.nodes(id).first() }
            else db.nodes(id)
        }.distinctUntilChanged().map(::Branches).flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), Branches(emptyList()))
    internal val budgetQuestion = generation.budget.pending
    internal fun replyRounds(row: Message) = db.replyRounds(row.chatId, row.id)
    internal val spendingWarning = book.map { it?.limits }.distinctUntilChanged().flatMapLatest { limits ->
        if (limits?.enabled != true) flowOf(null) else {
            // An open chat should lose yesterday's warning at midnight without waiting for a new charge.
            val clock = flow { while (true) { emit(Unit); delay(60_000L) } }
            db.spending().combine(clock) { rows, _ -> limits.evaluate(rows).takeIf { it.warn }?.reason() }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    internal val folders = db.folders().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    internal val tags = db.tags().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    internal val chatTags = db.chatTags().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    /** The saved settings exist but cannot be decrypted; the chat offers a reset (see [resetSettings]). */
    val settingsBroken = store.unreadable
    fun resetSettings(done: () -> Unit) {
        viewModelScope.launch {
            try { store.reset(); done() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem.value = tr("Не удалось сбросить настройки") }
        }
    }
    val bubble = store.profiles.map { it.bubble }.catch { emit("blue") }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "blue")
    val history = db.history().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val attachments = activeId.flatMapLatest { id -> media.dao.observe(id) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private val refreshedImages = MutableStateFlow<dev.kento.data.settings.ImageEndpoint?>(null)
    private val editingPicture = combine(activeId, attachments) { id, files ->
        files.any { it.chatId == id && it.messageId == null }
    }.distinctUntilChanged()
    val images = combine(store.profiles, editingPicture, refreshedImages) { book, edit, refreshed ->
        book.imageEndpoint(edit).refreshed(refreshed)
    }.catch { emit(dev.kento.data.settings.ImageEndpoint()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, dev.kento.data.settings.ImageEndpoint())
    val importing = MutableStateFlow(false)
    fun changeMedia(action: suspend () -> Unit) {
        if (sending.value || importing.value) return
        importing.value = true
        viewModelScope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem.value = (e as? dev.kento.data.net.ProviderIssue)?.message ?: tr("Не удалось прочитать файл. Проверьте формат и доступ.") }
            finally { importing.value = false }
        }
    }
    val search = saved.getStateFlow("webSearch", false)
    internal val deepPlan = MutableStateFlow<dev.kento.data.web.ResearchPlan?>(null)
    val imageMode = saved.getStateFlow("imageMode", false)
    val imageLoading = MutableStateFlow(false)
    val imageCatalogIssue = MutableStateFlow<String?>(null)
    private var imageRefresh: Job? = null

    fun setImageMode(active: Boolean) {
        if (active) deepPlan.value = null
        if (!sending.value) saved["imageMode"] = active
    }

    fun refreshImages() {
        imageRefresh?.cancel()
        imageRefresh = viewModelScope.launch {
            imageLoading.value = true
            imageCatalogIssue.value = null
            try {
                val edit = attachments.value.any { it.chatId == activeId.value && it.messageId == null }
                val endpoint = store.profiles.first().imageEndpoint(edit)
                if (!endpoint.configured) return@launch
                val items = api.images.models(endpoint)
                refreshedImages.value = endpoint.copy(catalog = items)
                store.updateBook { book -> if (book.images.sameAccount(endpoint))
                    book.copy(images = book.images.copy(catalog = items)) else book }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { imageCatalogIssue.value = friendlyError(e) }
            finally { imageLoading.value = false }
        }
    }

    fun chooseImage(model: String, editing: Boolean) {
        viewModelScope.launch {
            try { store.updateBook { book ->
                val endpoint = book.imageEndpoint(editing)
                if (endpoint.connectionId.isNotBlank() && book.profiles.any { it.id == endpoint.connectionId })
                    book.withRole(if (editing) "edit" else "image", endpoint.connectionId, model)
                else book.copy(images = if (editing) book.images.copy(editModel = model) else book.images.copy(generationModel = model))
            } }
            catch (e: Exception) { problem.value = tr("Не удалось сохранить модель изображений") }
        }
    }
    val progress = generation.progress
    /** Queries and pages of the reply being written. */
    val trail = generation.trail
    /** "Skip" on the search line: stop looking and answer with what was found. */
    fun skipSearch() { generation.skip.value = true }

    /** Costs span all branches. Temporary requests have no stored chat link; use their live message totals. */
    suspend fun spending(chat: String): Spending = withContext(Dispatchers.IO) {
        val rows = db.expenses(chat).map { it.modelId to it.amount }.ifEmpty {
            db.allMessages(chat).filter { it.usage.isNotBlank() }.map { it.model to dev.kento.data.net.Usage.decode(it.usage) }
        }
        val byModel = rows.groupingBy { it.first.ifBlank { "—" } }
            .fold(dev.kento.data.net.Usage()) { sum, item -> sum + item.second }
        Spending(byModel.values.fold(dev.kento.data.net.Usage()) { a, b -> a + b }, byModel)
    }

    /** What is left on both keys; a balance that cannot be read is null. */
    suspend fun balance(): Balances = withContext(Dispatchers.IO) {
        val book = runCatching { store.profiles.first() }.getOrNull() ?: return@withContext Balances(null, null, false)
        coroutineScope {
            val account = settings.value ?: book.active
            val endpoint = book.imageEndpoint(false)
            val text = async { runCatching { api.balances.text(account) }.getOrNull() }
            val pictures = async { if (endpoint.configured && endpoint.connectionId != account.id)
                runCatching { api.balances.images(endpoint) }.getOrNull() else null }
            Balances(text.await(), pictures.await(), endpoint.configured && endpoint.connectionId != account.id,
                account.displayName(), book.profiles.find { it.id == endpoint.connectionId }
                    ?.displayName() ?: dev.kento.data.settings.ConnectionPresets.get(endpoint.provider).name)
        }
    }

    fun toggleSearch() { if (!sending.value) saved["webSearch"] = !search.value }
    val input = voice.input
    private val limit = MutableStateFlow(60)
    internal val searchTarget = MutableStateFlow<Long?>(null)
    internal suspend fun searchableMessages(chat: String) = db.recent(chat, Int.MAX_VALUE).first()
    internal fun jumpTo(hit: ChatHit) {
        limit.value = maxOf(limit.value, hit.index + 1)
        searchTarget.value = hit.id
    }
    internal suspend fun exportSecrets() = store.profiles.first().secrets()
    val ready = MutableStateFlow(false)
    private var ownTask: Job? = null
    private var task: Job?
        get() = engine?.task ?: ownTask
        set(value) { if (engine != null) engine.task = value else ownTask = value }

    data class Page(val id: String, val rows: List<Message>, val hasMore: Boolean)
    val page = combine(activeId, limit) { id, n -> id to n }.flatMapLatest { (id, n) ->
        db.recent(id, n + 1).map { Page(id, it.take(n), it.size > n) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), Page("", emptyList(), false))

    init {
        viewModelScope.launch {
            recovery.await()
            // Restore the most recent pending attachment queue on a cold start.
            if (activeId.value.isEmpty()) saved["activeId"] = media.dao.latestDraft() ?: newId()
            ready.value = true
            settings.first { it != null }
            refreshModels(silent = true)
        }
    }

    /** The ID of the user's message being edited in the composer, 0 when none. */
    val editing = saved.getStateFlow("editing", 0L)
    private var draftBeforeEdit = ""
    fun startEdit(message: Message) {
        if (sending.value || importing.value || voice.listening || voice.finishing || message.role != "user" ||
            message.chatId != activeId.value) return
        if (editing.value == 0L) draftBeforeEdit = input.value
        saved["imageMode"] = false
        deepPlan.value = null
        saved["editing"] = message.id
        input.value = message.text
    }
    fun cancelEdit() {
        if (editing.value == 0L) return
        saved["editing"] = 0L
        input.value = draftBeforeEdit
        draftBeforeEdit = ""
    }

    /**
     * Finds chats by what was said in them, not only by title: an FTS prefix search over every message.
     * Returns chat ID to a short excerpt around the first match.
     */
    internal suspend fun findInChats(query: String): Map<String, dev.kento.data.db.ChatHit> {
        val terms = chatTerms(query)
        if (terms.isEmpty()) return emptyMap()
        val rows = try { db.searchText(terms.joinToString(" ") { "$it*" }) }
            catch (e: android.database.SQLException) {
                // Titles still match without the index; the reason goes to the journal.
                dev.kento.data.log.Journal.note("search", tr("Не удалось прочитать переписку"), e)
                emptyList()
            }
        return rows.distinctBy { it.chatId }.associateBy({ it.chatId }, { it.copy(text = chatExcerpt(it.text, terms)) })
    }

    /** A result in an unselected sibling must open that branch, not a chat in which it cannot be found. */
    internal fun openMatch(hit: dev.kento.data.db.ChatHit) {
        if (sending.value || importing.value) return
        select(hit.chatId)
        if (activeId.value != hit.chatId) return
        cancelEdit()
        changeChat {
            var path = db.pathIds(hit.chatId)
            if (hit.messageId !in path) {
                if (activeId.value != hit.chatId || !db.selectBranch(hit.chatId, hit.messageId)) return@changeChat
                path = db.pathIds(hit.chatId)
            }
            val index = path.indexOf(hit.messageId)
            if (activeId.value == hit.chatId && index >= 0) {
                limit.value = maxOf(limit.value, index + 1)
                searchTarget.value = hit.messageId
            }
        }
    }

    fun select(id: String) {
        if (sending.value || importing.value || id == activeId.value) return
        val previous = activeId.value
        voice.close()
        input.value = ""
        draftBeforeEdit = ""
        saved["editing"] = 0L
        limit.value = 60
        searchTarget.value = null
        saved["imageMode"] = false
        deepPlan.value = null
        saved["activeId"] = id
        if (previous.isNotBlank()) discardIfTemporary(previous)
    }
    fun newChat() = select(newId())
    fun older() { limit.value += 60 }

    private suspend fun purgeIfTemporary(chat: String) {
        val row = db.conversation(chat)?.takeIf { it.temporary } ?: return
        if (db.discardTemporary(chat) != 0) {
            generation.live.update { if (it?.id == row.leafId) null else it }
            media.recover()
        }
    }

    private fun discardIfTemporary(chat: String) {
        (engine?.scope ?: viewModelScope).launch(Dispatchers.IO) { selections.withLock { purgeIfTemporary(chat) } }
    }

    private var temporaryId: String? = null
    fun newTemporary() {
        if (!ready.value || sending.value || importing.value) return
        val id = newId()
        // Don't let a rapid second tap send a private question into the previously selected, permanent chat.
        importing.value = true
        viewModelScope.launch {
            try {
                selections.withLock {
                    db.ensureChat(Conversation(id, "", System.currentTimeMillis(), temporary = true,
                        assistantId = store.profiles.first().activeAssistantId, memoryMode = "off"))
                }
                temporaryId = id
                importing.value = false
                select(id)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem.value = tr("Не удалось обновить чат") }
            finally { importing.value = false }
        }
    }

    private fun changeChat(operation: suspend () -> Unit) {
        viewModelScope.launch {
            try { selections.withLock { operation() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem.value = tr("Не удалось обновить чат") }
        }
    }

    fun toggleArchive(chat: Conversation) = changeChat { db.archive(chat.id, !chat.archived) }
    fun organize(chat: String, folder: String, labels: String) =
        changeChat { db.organize(chat, folder, labels.split(',', ';')) }
    fun memoryMode(mode: String) {
        if (mode !in listOf("inherit", "on", "off") || sending.value) return
        val chat = activeId.value
        changeChat {
            db.ensureChat(Conversation(chat, "", System.currentTimeMillis(), assistantId = assistantId.value))
            db.memoryMode(chat, mode)
        }
    }

    fun chooseAssistant(id: String) {
        if (sending.value || importing.value) return
        val chat = activeId.value
        changeChat {
            store.updateBook { current ->
                require(id.isEmpty() || current.assistants.any { it.id == id })
                current.copy(activeAssistantId = id)
            }
            val selected = store.profiles.first().forChat(assistantId = id.ifBlank { "kento" })
            db.ensureChat(Conversation(chat, "", System.currentTimeMillis()))
            db.choose(chat, selected.id, selected.model, id)
        }
    }

    fun insertPrompt(text: String) { input.value = text }

    fun chooseBranch(id: Long, delete: Boolean = false) {
        if (sending.value || importing.value) return
        val chat = activeId.value
        cancelEdit()
        changeChat {
            if (delete) {
                if (db.deleteBranch(chat, id)) media.recover()
            } else db.selectBranch(chat, id)
        }
    }

    fun delete(id: String) {
        deleteMany(setOf(id))
    }

    /** Deletes a selection from the chat list at once; the open chat is replaced by a new one if it was among them. */
    fun deleteMany(ids: Set<String>) {
        if (ids.isEmpty() || sending.value || importing.value) return
        importing.value = true
        viewModelScope.launch {
            try {
                selections.withLock { db.deleteAll(ids) }
                media.recover()
                if (activeId.value in ids) {
                    generation.live.value = null
                    importing.value = false
                    select(newId())
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem.value = tr("Не удалось удалить чаты") }
            finally { importing.value = false }
        }
    }

    /** Pinned chats stay at the top of the drawer and of the full list. */
    fun pin(id: String, pinned: Boolean) {
        viewModelScope.launch {
            try { db.pin(id, pinned) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem.value = tr("Не удалось закрепить чат") }
        }
    }

    fun send() {
        val s = settings.value ?: return
        val text = input.value.trim()
        if (!ready.value || sending.value || importing.value) return
        if (!online(if (imageMode.value) images.value.baseUrl else s.baseUrl)) return
        val edited = editing.value
        if (deepPlan.value != null && (text.isBlank() || edited != 0L || attachments.value.any { it.messageId == null })) {
            problem.value = tr("Для исследования отправьте новый текстовый вопрос без вложений")
            return
        }
        if (edited != 0L && !imageMode.value) {
            if (text.isEmpty() || s.model.isBlank()) return
            voice.close()
            cancelEdit()
            launchGeneration(text, editQuestion = edited)
            return
        }
        val draft = attachments.value.filter { it.chatId == activeId.value && it.messageId == null }
        val image = if (imageMode.value) {
            if (text.isEmpty()) { problem.value = tr("Опишите изображение или нужные изменения"); return }
            if (draft.any { !it.mime.startsWith("image/") }) { problem.value = tr("Уберите файлы, которые не являются изображениями"); return }
            if (!images.value.configured) { problem.value = tr("Добавьте подключение в настройках изображений"); return }
            images.value.option(draft.size) ?: run { problem.value = if (images.value.configured) tr("Нет подходящей модели для этого запроса")
                  else tr("Добавьте подключение в настройках изображений"); return }
        } else null
        if (image == null && ((text.isEmpty() && draft.isEmpty()) || s.model.isBlank())) return
        voice.close()
        input.value = ""
        launchGeneration(text, image = image)
    }

    private fun online(url: String): Boolean {
        if (engine?.canReach(url) != false) return true
        problem.value = tr("Нет сети")
        return false
    }

    fun regenerate(reply: Long) {
        val s = settings.value ?: return
        val current = page.value
        if (!ready.value || sending.value || current.id != activeId.value) return
        val answer = current.rows.firstOrNull { it.id == reply } ?: return
        val prompt = current.rows.find { it.id == answer.parentId && it.role == "user" }
        if (answer.id != reply || answer.role != "assistant" || answer.state == "active") return
        var retryEndpoint: ImageEndpoint? = null
        val image = if (answer.imageGeneration) {
            if (answer.state == "done") return
            val count = attachments.value.count { it.chatId == current.id && it.messageId == answer.parentId }
            val endpoint = book.value?.imageEndpoint(count > 0)?.refreshed(refreshedImages.value)
            retryEndpoint = endpoint
            endpoint?.retryModel(answer.connectionId, answer.model, count)
                ?: run { problem.value = tr("Модель этого изображения недоступна в текущем каталоге"); return }
        } else null
        if (image == null && s.model.isBlank()) return
        if (!online(retryEndpoint?.baseUrl ?: s.baseUrl)) return
        launchGeneration(prompt?.text.orEmpty(), retry = reply, image = image, imageAccount = retryEndpoint)
    }

    fun compare(question: Message, models: List<ModelRef>) {
        if (models.distinct().size !in 2..3 || models.size !in 2..3) return
        if (!ready.value || sending.value || importing.value || question.chatId != activeId.value) return
        val accounts = book.value?.profiles ?: return
        if (models.any { ref -> accounts.find { it.id == ref.connectionId }?.let { !online(it.baseUrl) } == true }) return
        val id = activeId.value
        val useSearch = search.value
        sending.value = true
        engine?.begin()
        task = (engine?.scope ?: viewModelScope).launch {
            var replies = emptyList<Long>()
            try {
                withContext(Dispatchers.IO) {
                    val (snapshot, row) = selections.withLock { store.profiles.first() to db.conversation(id) }
                    val assistant = assistantFor(snapshot, row)
                    val selected = models.map { ref ->
                        snapshot.forChat(ref.connectionId, ref.modelId, assistant.ifBlank { "kento" }).also { account ->
                            check(account.id == ref.connectionId && account.model == ref.modelId && account.model.isNotBlank() &&
                                account.option()?.available != false && account.option()?.chatEligible() != false && account.configured)
                        }
                    }
                    replies = withContext(NonCancellable) {
                        db.compare(id, question.id, selected.map { it.id to it.model })
                    }
                    coroutineScope {
                        selected.forEachIndexed { index, profile ->
                            launch {
                                (if (index == 0) generation else generation.peer()).run(id, question.text,
                                    profile, snapshot, useSearch, store = store, preparedReply = replies[index],
                                    comparing = true, assistantId = assistant)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem.value = tr("Не удалось сравнить ответы") }
            finally {
                try { withContext(NonCancellable) { replies.forEach { db.endActive(it, "stopped") } } }
                catch (_: Exception) { problem.value = tr("Не удалось обновить чат") }
                finally {
                    sending.value = false
                    engine?.end(id)
                }
            }
        }
    }

    private suspend fun editWithFiles(chat: String, original: Long, text: String, s: Settings): Long {
        val previous = db.conversation(chat)?.leafId
        // Know the inserted id even if Stop races the transaction, so copying can be rolled back.
        val next = withContext(NonCancellable) { checkNotNull(db.edit(chat, original, text, s.model, s.id)) }
        val prompt = withContext(NonCancellable) { db.promptFor(chat, next) }
        try { media.copyForBranch(original, prompt.id) }
        catch (e: Exception) {
            withContext(NonCancellable) {
                db.deleteBranch(chat, prompt.id)
                if (previous != null) db.selectBranch(chat, previous)
                media.recover()
            }
            throw e
        }
        return next
    }

    private fun launchGeneration(text: String, retry: Long? = null, image: ImageModel? = null,
        editQuestion: Long? = null, imageAccount: ImageEndpoint? = if (image != null) images.value else null) {
        val id = activeId.value
        val deep = if (retry == null && image == null) deepPlan.value else null
        deepPlan.value = null
        val useSearch = search.value || deep != null
        // A same-frame stop can win before the provider and even before the first Room transaction.
        // Restore only an unaccepted submission, never a persisted question or a newer draft.
        val remainingDraft = input.value
        var recorded = false
        fun restoreUnsent() {
            if (recorded || retry != null || activeId.value != id || input.value != remainingDraft) return
            if (editQuestion != null) {
                draftBeforeEdit = remainingDraft
                saved["editing"] = editQuestion
            }
            if (deep != null) deepPlan.value = deep
            input.value = text
        }
        sending.value = true
        engine?.begin()
        task = (engine?.scope ?: viewModelScope).launch {
            try {
                withContext(Dispatchers.IO) {
                    val (book, row) = selections.withLock { store.profiles.first() to db.conversation(id) }
                    val assistant = assistantFor(book, row)
                    val selected = resolve(book, row)
                    // The prompt may sit on the next page when an earlier answer is retried.
                    val question = if (retry != null && text.isEmpty()) db.promptFor(id, retry).text else text
                    if (image != null) {
                        val count = if (retry != null) media.dao.sent(db.promptFor(id, retry).id).size
                            else media.dao.countDraft(id)
                        val endpoint = book.imageEndpoint(count > 0).refreshed(refreshedImages.value)
                        if (imageAccount == null || !endpoint.sameAccount(imageAccount) || !endpoint.configured ||
                            !image.accepts(count) || (retry == null && endpoint.option(count)?.id != image.id))
                            throw dev.kento.data.net.ProviderIssue(tr("Проверьте подключение для изображений"))
                        generation.image(id, question, endpoint, image, retry) { recorded = true }
                    }
                    else {
                        if (selected.model.isBlank() || selected.needsReview || selected.option()?.available == false ||
                            selected.option()?.chatEligible() == false ||
                            engine != null && !selected.configured)
                            throw dev.kento.data.net.ProviderIssue(tr("Подключите провайдера"))
                        if (!online(selected.baseUrl)) throw dev.kento.data.net.ProviderIssue(tr("Нет сети"))
                        val editedReply = editQuestion?.let { editWithFiles(id, it, question, selected).also { recorded = true } }
                        generation.run(id, question, selected, book, useSearch, retry, store = store, deep = deep,
                            preparedReply = editedReply, assistantId = assistant, recorded = { recorded = true })
                    }
                }
            } catch (e: CancellationException) { restoreUnsent(); throw e }
            catch (e: Exception) {
                problem.value = when {
                    e is dev.kento.data.net.ProviderIssue -> friendlyError(e)
                    retry != null -> tr("Не удалось повторить ответ")
                    editQuestion != null -> tr("Не удалось изменить сообщение")
                    else -> tr("Не удалось сохранить переписку")
                }
                restoreUnsent()
            } finally {
                sending.value = false
                engine?.end(id)
            }
        }
    }
    fun stop() { task?.cancel() }

    private var refresh: Job? = null
    /**
     * Reads the catalogue again when it is missing, saved by an older parser or a day old (Refuseless prices move);
     * [silent] skips the error message, for the refresh at start.
     */
    fun refreshModels(silent: Boolean = false) {
        val s = settings.value ?: return
        if (!s.configured || !silent && !online(s.baseUrl)) return
        if (!s.catalogStale() || refresh?.isActive == true) return
        refresh = viewModelScope.launch {
            try {
                val catalog = api.models(s)
                store.updateBook { previous ->
                    val current = previous.profiles.find { it.id == s.id && it.apiKey == s.apiKey && it.baseUrl == s.baseUrl }
                    if (current == null) previous else previous.put(current.copy(catalog = catalog, catalogLoaded = true,
                        catalogVersion = dev.kento.data.settings.CATALOG_VERSION, catalogAt = System.currentTimeMillis()))
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (!silent) problem.value = tr("Каталог моделей недоступен: ") + friendlyError(e) }
        }
    }
    fun choose(model: String, connectionId: String = settings.value?.id.orEmpty()) {
        if (sending.value || model.isBlank() || connectionId.isBlank()) return
        val chat = activeId.value
        viewModelScope.launch {
            try { selections.withLock {
                val snapshot = store.profiles.first()
                val profile = snapshot.profiles.first { it.id == connectionId }
                if (profile.option(model)?.let { !it.available || !it.chatEligible() } == true) return@launch
                val row = db.conversation(chat)
                if (row == null) {
                    store.updateBook { it.withRole("chat", connectionId, model) }
                    db.ensureChat(Conversation(chat, "", System.currentTimeMillis()))
                }
                db.choose(chat, connectionId, model, assistantFor(snapshot, row))
            } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem.value = tr("Не удалось сохранить выбор модели") }
        }
    }
    /** The reasoning level of the selected model; each model remembers its own. */
    fun chooseEffort(level: String) {
        if (sending.value) return
        val chat = activeId.value
        viewModelScope.launch {
            try { selections.withLock {
                val selected = resolve(store.profiles.first(), db.conversation(chat))
                store.updateBook { current ->
                    val account = current.profiles.find { it.id == selected.id } ?: return@updateBook current
                    current.put(account.withEffort(level, selected.model))
                }
            } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem.value = tr("Не удалось сохранить уровень рассуждений") }
        }
    }
    override fun onCleared() {
        val chat = activeId.value
        if (temporaryId == chat || conversation.value?.let { it.id == chat && it.temporary } == true) {
            val response = task
            (engine?.scope ?: CoroutineScope(Dispatchers.IO)).launch(Dispatchers.IO) {
                response?.cancelAndJoin()
                selections.withLock { purgeIfTemporary(chat) }
            }
        }
        voice.close()
        input.value = ""
    }
    private fun newId(): String = UUID.randomUUID().toString()
}
