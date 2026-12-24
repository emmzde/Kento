package dev.kento.feature.settings

import dev.kento.core.text.tr

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.kento.data.net.*
import dev.kento.data.settings.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The line under a page header: the result of a check, or, unless [good], what went wrong. */
data class SettingsMessage(val text: String, val good: Boolean = false)

class SettingsEditor(private val store: SettingsStore, private val api: Provider, val memory: dev.kento.data.db.MemoryDao,
    private val webAccess: dev.kento.data.web.SearchAccess, private val scheduleMemory: () -> Unit,
    private val backup: dev.kento.data.backup.Backup? = null): ViewModel() {
    /** Backup progress for its page: "…" prefix while running, "!" for a failure, plain text for a result. */
    val backupState = MutableStateFlow("")
    fun saveBackup(password: CharArray? = null, open: () -> java.io.OutputStream) {
        val work = backup ?: return
        backupState.value = tr("…Сохраняем копию")
        viewModelScope.launch {
            backupState.value = try { check(flush()); work.save(password, open); tr("Копия сохранена") }
            catch (e: CancellationException) { throw e }
            catch (_: dev.kento.data.backup.BackupSizeException) { tr("!Превышен размер резервной копии") }
            catch (e: Exception) {
                dev.kento.data.log.Journal.note("backup", tr("Копия не сохранена") + ": " + e.javaClass.simpleName)
                tr("!Не удалось сохранить копию")
            } finally { password?.fill('\u0000') }
        }
    }
    fun restoreBackup(password: CharArray? = null, open: () -> java.io.InputStream) {
        val work = backup ?: return
        restoring.value = true
        resetCheck()
        imageCheck?.cancel()
        backupState.value = tr("…Восстанавливаем")
        viewModelScope.launch {
            backupState.value = try {
                check(flush())
                val done = work.restore(password, open)
                book.value = store.profiles.first()
                tr("Восстановлено: чатов {0}, сообщений {1}, файлов {2}", done.chats, done.messages, done.files) +
                    if (done.skipped > 0) tr(". Уже были на телефоне: {0}", done.skipped) else ""
            } catch (e: CancellationException) { throw e }
            catch (_: dev.kento.data.backup.BackupPasswordException) {
                if (password == null) tr("!Включите «Копия с паролем» и введите пароль")
                else tr("!Неверный пароль или копия повреждена")
            }
            catch (_: dev.kento.data.backup.BackupSizeException) { tr("!Превышен размер резервной копии") }
            catch (e: Exception) {
                dev.kento.data.log.Journal.note("backup", tr("Копия не восстановлена") + ": " + e.javaClass.simpleName)
                tr("!Файл не похож на копию Kento или повреждён")
            } finally { password?.fill('\u0000'); restoring.value = false }
        }
    }
    val book = MutableStateFlow<ProfileBook?>(null)
    val message = MutableStateFlow<SettingsMessage?>(null)
    val checking = MutableStateFlow(false)
    private val pending = mutableListOf<(ProfileBook) -> ProfileBook>()
    private var writer: Job? = null
    val writeFailed = MutableStateFlow(false)
    val restoring = MutableStateFlow(false)
    private var checkJob: Job? = null
    val probe = MutableStateFlow("")
    private var probeJob: Job? = null
    fun testInstance() {
        val web = book.value?.web ?: return
        probeJob?.cancel()
        probe.value = tr("Проверяем JSON…")
        probeJob = viewModelScope.launch {
            try {
                val hits = webAccess.search(web.copy(engine = "SearXNG"), "Android")
                probe.value = tr("JSON доступен · результатов: ") + hits.size
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { probe.value = friendlyError(e) }
        }
    }
    private var load: Job? = null

    fun open() {
        if (book.value != null) return
        load = viewModelScope.launch {
            try {
                val loaded = store.profiles.first()
                if (store.unreadable.value) message.value = SettingsMessage(tr("Не удалось открыть защищённые настройки"))
                else book.value = loaded
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message.value = SettingsMessage(tr("Не удалось открыть защищённые настройки")) }
        }
    }
    suspend fun flush(): Boolean {
        writer?.join()
        return pending.isEmpty()
    }

    fun close() {
        load?.cancel()
        imageCheck?.cancel()
        speechCheck?.cancel()
        probeJob?.cancel()
        probe.value = ""
        resetCheck()
        if (pending.isEmpty()) book.value = null
    }
    private fun resetCheck() {
        checkJob?.cancel()
        checking.value = false
        message.value = null
    }
    fun edit(change: (Settings) -> Settings) {
        val old = book.value?.active ?: return
        if (!old.sameTarget(change(old))) resetCheck()
        changeBook { current ->
            val active = current.profiles.firstOrNull { it.id == old.id } ?: return@changeBook current
            val next = change(active)
            current.put(if (active.sameTarget(next)) next else next.copy(apiKey = next.apiKey.trim(),
                catalog = emptyList(), catalogLoaded = false, catalogAt = 0))
        }
    }
    private fun Settings.sameTarget(other: Settings) = id == other.id && baseUrl == other.baseUrl &&
        apiKey == other.apiKey && provider == other.provider && compatibility == other.compatibility &&
        proxy == other.proxy && needsReview == other.needsReview
    fun addAccount(preset: ConnectionPreset) {
        resetCheck()
        val account = preset.create()
        changeBook { it.activate(account) }
    }
    fun switchTo(id: String) {
        resetCheck()
        changeBook { b -> b.profiles.firstOrNull { it.id == id }?.let(b::activate) ?: b }
    }
    fun remove(id: String) {
        resetCheck()
        val replacement = Settings(id = java.util.UUID.randomUUID().toString())
        changeBook { it.removeAccount(id, replacement) }
        RequestHistory.forget(id)
    }
    fun role(role: String, id: String, model: String) {
        if (role == "chat") resetCheck()
        changeBook { it.withRole(role, id, model) }
    }
    internal suspend fun balance(s: Settings): Balance? = if (s.needsReview) null else api.balances.text(s)
    internal fun probeCost(s: Settings): Double? = if (s.needsReview) null else api.probeEstimate(s)
    internal fun checkModel(s: Settings) {
        if (book.value?.active != s || s.needsReview || checking.value || api.probeEstimate(s) == null) return
        checking.value = true
        checkJob = viewModelScope.launch {
            try {
                val result = api.probe(s)
                if (book.value?.active == s) message.value = SettingsMessage(result, good = true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message.value = SettingsMessage(diagnostic(s, e)) }
            finally { checking.value = false }
        }
    }
    private fun origin(url: String) = url.trim().toHttpUrlOrNull()?.let { Triple(it.scheme, it.host, it.port) }
    private fun usd(value: Double) = "$" + java.math.BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
    fun editWeb(change: (WebSettings) -> WebSettings) {
        probeJob?.cancel()
        probe.value = ""
        changeBook { it.copy(web = change(it.web)) }
    }
    fun editBubble(id: String) { changeBook { it.copy(bubble = id) } }

    /** The OpenUncensored key; another key drops the old catalogue. */
    fun editImages(change: (ImageEndpoint) -> ImageEndpoint) {
        val old = book.value?.images ?: return
        if (old.apiKey != change(old).apiKey || old.baseUrl != change(old).baseUrl) {
            imageCheck?.cancel()
            checkingImages.value = false
        }
        changeBook { current ->
            val next = change(current.images)
            current.copy(images = when {
                current.images.baseUrl != next.baseUrl && current.images.connectionId == next.connectionId ->
                    next.copy(apiKey = "", catalog = emptyList())
                current.images.apiKey != next.apiKey -> next.copy(apiKey = next.apiKey.trim(), catalog = emptyList())
                else -> next
            })
        }
    }
    val checkingImages = MutableStateFlow(false)
    internal suspend fun imageModels(endpoint: ImageEndpoint) = api.images.models(endpoint)
    private var imageCheck: Job? = null
    fun checkImages() {
        val endpoint = book.value?.images ?: return
        if (checkingImages.value) return
        checkingImages.value = true
        imageCheck = viewModelScope.launch {
            try {
                // The catalogue is public; the balance proves the key, so a typo shows here and not at the first picture.
                val models = api.images.models(endpoint)
                val balance = if (endpoint.provider == "openuncensored") api.balances.images(endpoint) else null
                val b = book.value ?: return@launch
                if (b.images != endpoint) return@launch
                changeBook { current ->
                    if (current.images == endpoint) current.copy(images = current.images.copy(catalog = models))
                    else current
                }
                message.value = SettingsMessage(if (endpoint.provider != "openuncensored") tr("Каталог доступен · моделей: ") + models.size
                    else if (balance == null) tr("Каталог доступен, но OpenUncensored не вернул баланс")
                    else tr("Каталог доступен · моделей изображений: {0} · баланс {1}", models.size, usd(balance.amount)), good = true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message.value = SettingsMessage(tr("API изображений: ") + friendlyError(e)) }
            finally { checkingImages.value = false }
        }
    }
    /** Cloud dictation. Another server drops the key, as for the image API. */
    fun editSpeech(change: (dev.kento.data.settings.SpeechEndpoint) -> dev.kento.data.settings.SpeechEndpoint) {
        speechCheck?.cancel()
        changeBook { current ->
            val old = current.speech
            val next = change(old)
            current.copy(speech = if (old.baseUrl.isNotBlank() && origin(old.baseUrl) != origin(next.baseUrl))
                next.copy(apiKey = "") else next)
        }
    }
    private var speechCheck: Job? = null
    val checkingSpeech = MutableStateFlow(false)
    fun checkSpeech() {
        val endpoint = book.value?.speech ?: return
        if (!validBase(endpoint.baseUrl.trim())) { message.value = SettingsMessage(tr("Введите HTTPS или локальный HTTP-адрес")); return }
        if (checkingSpeech.value) return
        checkingSpeech.value = true
        speechCheck = viewModelScope.launch {
            try {
                // Half a second of quiet: proves address, key and model at the cost of a fraction of a cent.
                dev.kento.data.media.SpeechApi().transcribe(endpoint, FloatArray(8_000))
                message.value = SettingsMessage(tr("Распознавание речи работает"), good = true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message.value = SettingsMessage(friendlyError(e)) }
            finally { checkingSpeech.value = false }
        }
    }
    fun editMemory(change: (MemorySettings) -> MemorySettings) { changeBook { it.copy(memory = change(it.memory)) } }
    /** An unsupported balance endpoint is not evidence that the supplied key was rejected. */
    fun check() {
        val snapshot = book.value ?: return
        val s = snapshot.active.copy(allSecrets = snapshot.secrets())
        if (checking.value) return
        if (s.needsReview) { message.value = SettingsMessage(tr("Сначала подтвердите адрес подключения")); return }
        if (!validBase(s.baseUrl.trim())) { message.value = SettingsMessage(tr("Введите HTTPS или локальный HTTP-адрес")); return }
        checking.value = true
        checkJob = viewModelScope.launch {
            try {
                val models = api.models(s)
                val balance = if (s.apiKey.isBlank()) null else api.balances.text(s)
                val b = book.value ?: return@launch
                if (!b.active.sameTarget(s)) return@launch
                val now = System.currentTimeMillis()
                changeBook { current ->
                    if (!current.active.sameTarget(s)) current
                    else current.replace(current.active.copy(catalog = models, catalogLoaded = true,
                        catalogVersion = CATALOG_VERSION, catalogAt = now))
                }
                message.value = SettingsMessage(tr("Каталог доступен · моделей: ") + models.size + when {
                    !s.configured -> tr(" · без ключа чат не ответит")
                    balance == null && s.provider == "refuseless" -> tr(" · баланс недоступен")
                    balance == null -> ""
                    else -> tr(" · доступно {0}", if (balance.currency.equals("USD", true)) usd(balance.amount)
                        else balance.amount.toString() + " " + balance.currency)
                }, good = true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message.value = SettingsMessage(diagnostic(s, e)) }
            finally { checking.value = false }
        }
    }
    // Apply immediately for typing and switches. Replay the same pure edits against DataStore's
    // latest book so an in-flight catalogue refresh isn't overwritten by an older screen snapshot.
    internal fun changeBook(change: (ProfileBook) -> ProfileBook) {
        val current = book.value ?: return
        if (restoring.value) return
        val next = change(current)
        if (next == current) return
        book.value = next
        pending.add(change)
        persist()
    }

    fun persist() {
        if (writer?.isActive == true) return
        writeFailed.value = false
        writer = viewModelScope.launch {
            try {
                while (pending.isNotEmpty()) {
                    val batch = pending.toList()
                    var schedule = false
                    store.updateBook { current ->
                        val result = batch.fold(current) { value, apply -> apply(value) }
                        schedule = result.memory.enabled && result.memory.background &&
                            (result.memory != current.memory || result.active.memoryModel != current.active.memoryModel ||
                                result.active.apiKey != current.active.apiKey || result.active.model != current.active.model)
                        result
                    }
                    pending.subList(0, batch.size).clear()
                    if (schedule) scheduleMemory()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { writeFailed.value = true }
        }
    }
}
