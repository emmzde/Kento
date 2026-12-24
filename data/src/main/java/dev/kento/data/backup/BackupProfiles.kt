package dev.kento.data.backup

import dev.kento.data.db.SpendingLimits
import dev.kento.data.net.validBase
import dev.kento.data.settings.*
import dev.kento.data.tools.SkillImport
import dev.kento.data.tools.ToolSettings
import dev.kento.llm.ConnectionProxy
import kotlinx.serialization.json.*
import java.util.UUID

/** Structured credentials are always dropped. This also catches copies pasted in a prompt or tool result. */
internal class BackupRedactor(book: ProfileBook) {
    private val secrets = book.secrets().flatMap {
        listOf(it, it.removePrefix("Bearer "), it.removePrefix("Basic "))
    }.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
    private val short = secrets.filter { it.length < 4 }.associateWith {
        Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(it) + "(?![\\p{L}\\p{N}])")
    }

    fun text(raw: String): String {
        if (raw.isEmpty()) return raw
        return secrets.fold(raw) { str, secret ->
            // A one-character proxy login is not a substring to remove from every sentence or URL.
            if (secret !in str) str else short[secret]?.replace(str, "•••") ?: str.replace(secret, "•••")
        }
    }

    fun settings(book: ProfileBook): ProfileBook {
        val safe = withoutKeys(book)
        if (secrets.isEmpty()) return safe
        // A proxy login such as "user" or "local" must not rewrite systemRole or the host "localhost".
        // These identifiers have no credential slots. The actual credential fields are already empty.
        val identifiers = setOf("id", "activeId", "connectionId", "assistantId", "modelId", "activeAssistantId",
            "provider", "host", "systemRole", "authHeader", "protocol", "reasoning", "toolChoice", "toolMode",
            "type", "engine", "memoryMode", "replay", "permissions")
        fun clean(value: JsonElement, field: String = ""): JsonElement = when (value) {
            is JsonObject -> if (field == "permissions") value else JsonObject(value.mapValues { clean(it.value, it.key) })
            is JsonArray -> JsonArray(value.map { clean(it, field) })
            is JsonPrimitive -> when {
                !value.isString || field in identifiers -> value
                field == "baseUrl" || field == "url" -> JsonPrimitive(secrets.filter { it.length >= 10 }
                    .fold(value.content) { url, secret -> url.replace(secret, "•••") })
                else -> JsonPrimitive(text(value.content))
            }
        }
        return Json.decodeFromJsonElement(clean(Json.encodeToJsonElement(safe)))
    }
}

private fun ConnectionProxy.clean() = copy(username = "", password = "")

internal fun withoutKeys(book: ProfileBook) = book.copy(
    profiles = book.profiles.map { account ->
        account.copy(apiKey = "", proxy = account.proxy?.clean(),
            compatibility = account.compatibility.copy(headers = emptyMap()),
            // Cached catalogs are refreshed by the user, not restored as trusted provider data.
            catalog = emptyList(), catalogLoaded = false, catalogAt = 0, catalogVersion = 0,
            logRequests = false, fallbacks = emptyList(), allSecrets = emptyList(), tools = ToolSettings(),
            backgroundConnection = null)
    },
    web = book.web.copy(tavilyKey = "", braveKey = "", serperKey = "", exaKey = ""),
    images = book.images.copy(apiKey = "", proxy = book.images.proxy?.clean(), catalog = emptyList()),
    speech = book.speech.copy(apiKey = "", proxy = book.speech.proxy?.clean()),
    privacy = PrivacySettings(), weeklyUpdates = false, tools = book.tools.forBackup()
)

internal data class ImportedProfiles(
    val book: ProfileBook, val connections: Map<String, String>, val assistants: Map<String, String>
) {
    fun connection(id: String) = if (id.isBlank()) "" else connections[id] ?: "missing-$id"
    fun chat(c: BackupChat) = c.copy(
        connectionId = connection(c.connectionId), assistantId = assistants[c.assistantId].orEmpty(),
        messages = c.messages.map { it.copy(connectionId = connection(it.connectionId)) }
    )
}

/**
 * Never attach a local key to an imported URL, map a proxy onto an existing account, or grant permissions.
 * A second import with the same conflicting ID reuses the same inert account rather than creating duplicates.
 */
internal fun importProfiles(current: ProfileBook, incoming: ProfileBook): ImportedProfiles {
    val source = withoutKeys(incoming)
    val fresh = current.profiles == listOf(Settings()) && current.roles.isEmpty()
    val keep = if (fresh) emptyList() else current.profiles
    val profiles = keep.associateByTo(linkedMapOf()) { it.id }
    val ids = mutableMapOf<String, String>()
    val added = mutableSetOf<String>()
    for (account in source.profiles) {
        require(account.id.isNotBlank())
        val proxy = account.proxy?.also { it.validate() }
        val clean = account.copy(needsReview = account.needsReview || account.configured ||
            proxy != null || account.reserve.isNotEmpty(),
            // Keep credentials and skills inactive. Second pass remaps reserve connections after all IDs are known.
            proxy = proxy, reserve = emptyMap(), skillIds = emptySet())
        require(clean.baseUrl.isBlank() || validBase(clean.baseUrl))
        clean.compatibility.validate()
        var id = account.id
        var index = 0
        while (true) {
            val old = profiles[id] ?: break
            if (old.provider == clean.provider && old.baseUrl == clean.baseUrl) break
            val seed = listOf(account.id, clean.provider, clean.baseUrl, (++index).toString()).joinToString("\u0000")
            id = UUID.nameUUIDFromBytes(seed.toByteArray()).toString()
        }
        ids[account.id] = id
        if (id !in profiles) {
            added += id
            profiles[id] = clean.copy(id = id)
        }
    }
    for (account in source.profiles) {
        val id = ids.getValue(account.id)
        if (id !in added || account.reserve.isEmpty()) continue
        val reserve = account.reserve.filterKeys { it.isNotBlank() }.mapValues { (_, candidates) ->
            candidates.mapNotNull { candidate ->
                val destination = ids[candidate.connectionId] ?: return@mapNotNull null
                // A backup cannot add an already configured local account to a fallback chain.
                if (destination !in added || destination == id || candidate.modelId.isBlank()) return@mapNotNull null
                candidate.copy(connectionId = destination)
            }.distinct()
        }.filterValues { it.isNotEmpty() }
        profiles[id] = profiles.getValue(id).copy(reserve = reserve)
    }
    val activeId = if (fresh) ids.getValue(source.active.id) else current.activeId
    val roles = if (fresh) source.roles.mapNotNull { (role, ref) ->
        if (role !in setOf("chat", "background", "image", "edit", "speech", "tts", "voice")) return@mapNotNull null
        val id = ids[ref.connectionId] ?: return@mapNotNull null
        role to ref.copy(connectionId = id)
    }.toMap() else current.roles
    val assistants = current.assistants.associateByTo(linkedMapOf()) { it.id }
    val assistantIds = mutableMapOf<String, String>()
    for (assistant in source.assistants) {
        if (assistant.id.isBlank()) continue
        val account = ids[assistant.connectionId].orEmpty()
        val item = assistant.copy(connectionId = account, modelId = assistant.modelId.takeIf { account.isNotBlank() }.orEmpty(),
            skillIds = emptySet())
        val old = assistants[item.id]
        val id = if (old == null || old == item) item.id else UUID.nameUUIDFromBytes(
            Json.encodeToString(item).toByteArray()).toString()
        assistantIds[item.id] = id
        if (id !in assistants) assistants[id] = item.copy(id = id)
    }
    val existingSkills = current.profiles.flatMap { it.skillIds }.toSet() + current.assistants.flatMap { it.skillIds }
    val tools = current.tools.copy(
        permissions = if (fresh) source.tools.permissions + current.tools.permissions else current.tools.permissions,
        servers = (current.tools.servers + source.tools.servers.filter {
            runCatching { it.validate() }.isSuccess
        }).distinctBy { it.id },
        skills = (current.tools.skills + source.tools.skills.filterNot { it.name in existingSkills }).distinctBy { it.name }
    )
    require(tools.skills.sumOf { it.sizeBytes().toLong() } <= SkillImport.MAX_LIBRARY)
    // Legacy endpoints stay inert until the user explicitly reviews the connection or supplies a key.
    val speech = if (fresh && current.speech == SpeechEndpoint()) roles["speech"]?.let {
        SpeechEndpoint(model = it.modelId, connectionId = it.connectionId)
    } else null
    val images = if (fresh && current.images == ImageEndpoint()) {
        // Preserve 0.6's separate generation/edit choices even if its legacy key had already been stripped.
        ImageEndpoint(generationModel = roles["image"]?.modelId ?: source.images.generationModel,
            editModel = roles["edit"]?.modelId ?: source.images.editModel)
    } else current.images
    val imported = current.copy(
        profiles = profiles.values.toList(), activeId = activeId, roles = roles,
        assistants = assistants.values.toList(), prompts = (current.prompts + source.prompts).distinctBy { it.id },
        tools = tools, images = images, speech = speech ?: current.speech,
        voice = if (fresh && current.voice == VoiceOptions()) source.voice else current.voice,
        bubble = if (fresh) source.bubble else current.bubble,
        memory = if (fresh && current.memory == MemorySettings()) source.memory else current.memory,
        web = if (fresh && current.web == WebSettings()) source.web.copy(modelDecides = false) else current.web,
        limits = if (fresh && current.limits == SpendingLimits()) source.limits else current.limits
    )
    return ImportedProfiles(imported, ids, assistantIds)
}
