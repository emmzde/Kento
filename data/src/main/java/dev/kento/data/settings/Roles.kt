package dev.kento.data.settings

import dev.kento.data.net.ImageModel
import dev.kento.data.net.validBase
import kotlinx.serialization.Serializable

@Serializable
data class ModelRef(val connectionId: String, val modelId: String)

@Serializable
data class PrivacySettings(val lock: Boolean = false, val lockMinutes: Int = 0, val secure: Boolean = false)

@Serializable
data class AssistantProfile(
    val id: String,
    val name: String,
    val glyph: String = "Person",
    val instructions: String = "",
    val connectionId: String = "",
    val modelId: String = "",
    val effort: String = "",
    val memoryMode: String = "inherit",
    val sampling: Sampling = Sampling(),
    val skillIds: Set<String> = emptySet(),
    val disabledTools: Set<String> = emptySet()
)

@Serializable
data class PromptTemplate(val id: String, val name: String, val text: String) {
    private fun pattern() = Regex("""\{\{\s*([^{}\r\n]{1,80}?)\s*\}\}""")
    fun variables(): List<String> = pattern().findAll(text).map { it.groupValues[1].trim() }
        .filter { it.isNotEmpty() }.distinct().toList()
    // One pass. Substituted text is literal, even when it contains '$' or more braces.
    fun render(values: Map<String, String>): String = pattern().replace(text) {
        values[it.groupValues[1].trim()] ?: it.value
    }
}

fun ProfileBook.privateValues(): List<String> = buildList {
    profiles.forEach { s ->
        add(s.apiKey)
        addAll(s.compatibility.headers.values)
        s.proxy?.let { add(it.username); add(it.password) }
    }
    add(web.braveKey); add(web.tavilyKey); add(web.serperKey); add(web.exaKey)
    add(images.apiKey); add(speech.apiKey)
    listOfNotNull(images.proxy, speech.proxy).forEach { add(it.username); add(it.password) }
    addAll(tools.secrets())
}.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }

fun ProfileBook.redact(text: String): String = secrets().fold(text) { value, secret -> value.replace(secret, "•••") }

fun Settings.displayName(): String = name.trim().ifBlank { ConnectionPresets.get(provider).name }

/** The default assistant and its three instruction blocks belong to Kento, not to a key. */
private fun Settings.withDefaults(defaults: Settings) = copy(
    systemPrompt = defaults.systemPrompt, promptFormat = defaults.promptFormat, promptValues = defaults.promptValues,
    promptClock = defaults.promptClock, historyTokens = defaults.historyTokens, disabledTools = defaults.disabledTools,
    skillIds = defaults.skillIds)

fun ProfileBook.activate(account: Settings): ProfileBook = put(account.withDefaults(active), select = true)

internal fun ProfileBook.resolveRole(role: String): Settings? {
    val selection = roles[role] ?: return null
    val account = profiles.find { it.id == selection.connectionId } ?: return null
    if (selection.modelId.isBlank() || account.needsReview) return null
    return account.copy(model = selection.modelId, allSecrets = privateValues())
}

private fun ProfileBook.forImages(source: Settings, modelId: String, edit: Boolean): ImageEndpoint {
    val same = images.connectionId == source.id && images.baseUrl == source.baseUrl && images.apiKey == source.apiKey
    val options = if (same) images.catalog else emptyList()
    val catalog = if (modelId.isBlank() || options.any { it.id == modelId }) options
        else options + ImageModel(modelId, edit = edit)
    return ImageEndpoint(apiKey = source.apiKey, provider = source.provider, baseUrl = source.baseUrl,
        connectionId = source.id, proxy = source.proxy, catalog = catalog,
        generationModel = if (!edit) modelId else if (same) images.generationModel else "",
        editModel = if (edit) modelId else if (same) images.editModel else "")
}

internal fun ProfileBook.resolveImage(edit: Boolean): ImageEndpoint {
    val role = if (edit) "edit" else "image"
    if (roles[role]?.connectionId?.let { id -> profiles.find { it.id == id }?.needsReview } == true) return ImageEndpoint()
    val source = forRole(role) ?: return images
    return forImages(source, source.model, edit)
}

internal fun ProfileBook.assignRole(role: String, connectionId: String, modelId: String): ProfileBook {
    require(role in setOf("chat", "background", "image", "edit", "speech", "tts", "voice"))
    val account = profiles.firstOrNull { it.id == connectionId }
    if (account?.needsReview == true) return this
    if (account == null || modelId.isBlank()) {
        val next = copy(roles = roles - role)
        return when (role) {
            "speech" -> next.copy(speech = SpeechEndpoint())
            "image" -> next.copy(images = ImageEndpoint())
            "edit" -> next.copy(images = images.copy(editModel = ""))
            "background" -> next.copy(profiles = profiles.map { it.copy(memoryModel = "") })
            "chat" -> next.copy(profiles = profiles.map { if (it.id == activeId) it.copy(model = "") else it })
            else -> next
        }
    }
    val ref = ModelRef(account.id, modelId.trim())
    val next = copy(roles = roles + (role to ref))
    return when (role) {
        "chat" -> next.activate(account.copy(model = ref.modelId))
        "background" -> next.copy(profiles = profiles.map {
            if (it.id == account.id) it.copy(memoryModel = ref.modelId) else it.copy(memoryModel = "")
        })
        "speech" -> next.copy(speech = SpeechEndpoint(account.baseUrl, account.apiKey, ref.modelId, account.proxy, account.id))
        "image" -> next.copy(images = forImages(account, ref.modelId, false))
        "edit" -> if (images.connectionId == account.id) next.copy(images = forImages(account, ref.modelId, true)) else next
        else -> next
    }
}

/** Account edits are id-scoped: never replace a different account just because the active tab changed. */
fun ProfileBook.put(account: Settings, select: Boolean = false): ProfileBook {
    require(account.id.isNotBlank())
    val old = profiles.firstOrNull { it.id == account.id }
    val edited = if (old != null && old.baseUrl != account.baseUrl) account.copy(
        apiKey = "", catalog = emptyList(), catalogAt = 0, catalogLoaded = false,
        compatibility = account.compatibility.copy(headers = emptyMap()), overrides = emptyMap(), reserve = emptyMap()
    ) else account
    val list = if (old == null) profiles + edited else profiles.map { if (it.id == edited.id) edited else it }
    val active = if (select || list.none { it.id == activeId }) edited.id else activeId
    val chatRef = if (active != edited.id) roles else if (edited.model.isBlank()) roles - "chat"
        else roles + ("chat" to ModelRef(edited.id, edited.model))
    val updated = copy(profiles = list, activeId = active, roles = chatRef)
    val imagesUpdated = if (images.connectionId == edited.id) updated.forImages(edited, images.generationModel, false) else images
    val speechUpdated = if (speech.connectionId == edited.id) speech.copy(
        baseUrl = if (edited.needsReview) "" else edited.baseUrl, apiKey = edited.apiKey, proxy = edited.proxy) else speech
    return updated.copy(images = imagesUpdated, speech = speechUpdated)
}

fun ProfileBook.removeAccount(id: String, replacement: Settings = Settings(id = java.util.UUID.randomUUID().toString())): ProfileBook {
    if (profiles.none { it.id == id }) return this
    require(replacement.id != id)
    val remaining = profiles.filterNot { it.id == id }.map { account ->
        account.copy(reserve = account.reserve.mapValues { (_, refs) -> refs.filterNot { it.connectionId == id } })
    }.ifEmpty { listOf(replacement) }
    val selected = remaining.firstOrNull { it.id == activeId } ?: remaining.first()
    val trimmed = roles.filterValues { it.connectionId != id }
    return copy(profiles = remaining.map { if (it.id == selected.id) it.withDefaults(active) else it }, activeId = selected.id,
        roles = if (selected.model.isEmpty()) trimmed - "chat" else trimmed + ("chat" to ModelRef(selected.id, selected.model)),
        images = if (images.connectionId == id) ImageEndpoint() else images,
        speech = if (speech.connectionId == id) SpeechEndpoint() else speech,
        assistants = assistants.map { if (it.connectionId == id) it.copy(connectionId = "", modelId = "") else it })
}

internal fun ProfileBook.resolveChat(connectionId: String, modelId: String, assistantId: String): Settings {
    val assistant = assistants.firstOrNull { it.id == assistantId.ifBlank { activeAssistantId } }
    val preferred = connectionId.ifBlank { assistant?.connectionId.orEmpty() }.ifBlank { activeId }
    val account = profiles.find { it.id == preferred }
        // A chat's provider was removed. Never silently transmit the chat to a different account.
        ?: return Settings(id = preferred, apiKey = "", model = "", baseUrl = "")
    val selected = modelId.ifBlank { assistant?.modelId?.takeIf { assistant.connectionId == account.id }.orEmpty() }
        .ifBlank { account.model }
    val secrets = privateValues()
    val background = forRole("background")
    val defaults = active
    val instructions = assistant?.instructions?.takeUnless { it.isBlank() } ?: defaults.systemPrompt
    val base = account.copy(model = selected, systemPrompt = instructions, promptFormat = defaults.promptFormat,
        promptValues = defaults.promptValues, promptClock = defaults.promptClock,
        tools = tools, allSecrets = secrets, backgroundConnection = background,
        skillIds = assistant?.skillIds ?: defaults.skillIds, disabledTools = assistant?.disabledTools ?: defaults.disabledTools)
    val chosen = if (assistant == null) base else base.let {
        if (assistant.effort.isBlank()) it else it.withEffort(assistant.effort)
    }.let { if (assistant.sampling.isDefault()) it else it.withSampling(assistant.sampling) }
    val candidates = account.reserve[selected].orEmpty().distinct().mapNotNull { ref ->
        val alternate = profiles.find { it.id == ref.connectionId && it.configured } ?: return@mapNotNull null
        if (ref.modelId.isBlank() || ref.connectionId == preferred && ref.modelId == selected) return@mapNotNull null
        alternate.copy(model = ref.modelId, allSecrets = secrets, tools = tools, skillIds = base.skillIds,
            disabledTools = base.disabledTools, systemPrompt = instructions, promptFormat = base.promptFormat,
            promptValues = base.promptValues, promptClock = base.promptClock)
    }
    return chosen.copy(fallbacks = candidates)
}

/** Convert the 0.6 book, including its two independent endpoint records, into reusable accounts. */
internal fun ProfileBook.upgradeEndpoints(): ProfileBook {
    val accounts = profiles.distinctBy { it.id }.toMutableList()
    if (accounts.isEmpty()) accounts += Settings()
    val selected = accounts.firstOrNull { it.id == activeId } ?: accounts.first()
    val assignments = roles.toMutableMap()
    fun assign(role: String, account: Settings, model: String) {
        if (model.isNotBlank()) assignments[role] = ModelRef(account.id, model)
    }
    assign("chat", selected, selected.model)
    assign("background", selected, selected.background())
    fun account(base: String, key: String, kind: String, title: String): Settings {
        accounts.find { it.baseUrl.trimEnd('/') == base.trimEnd('/') && it.apiKey == key }?.let { return it }
        val id = generateSequence(0) { it + 1 }.map { if (it == 0) kind else "$kind-$it" }
            .first { candidate -> accounts.none { it.id == candidate } }
        return Settings(id = id, provider = kind, name = title, apiKey = key, baseUrl = base).also { accounts += it }
    }
    val pictures = if (images.configured && validBase(images.baseUrl)) {
        val target = account(images.baseUrl, images.apiKey, images.provider, "OpenUncensored")
        assign("image", target, images.generationModel)
        assign("edit", target, images.editModel)
        images.copy(connectionId = target.id)
    } else images
    val dictation = if (speech.configured && validBase(speech.baseUrl)) {
        val kind = when (runCatching { java.net.URI(speech.baseUrl).host?.lowercase() }.getOrNull()) {
            "api.groq.com" -> "groq"
            "api.openai.com" -> "openai"
            else -> "custom"
        }
        val target = account(speech.baseUrl, speech.apiKey, kind, "Whisper")
        assign("speech", target, speech.model)
        speech.copy(connectionId = target.id)
    } else speech
    return copy(profiles = accounts, activeId = selected.id, roles = assignments, images = pictures,
        speech = dictation, version = BOOK_VERSION)
}
