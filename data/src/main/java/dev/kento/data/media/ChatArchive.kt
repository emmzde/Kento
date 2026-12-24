package dev.kento.data.media

import androidx.room.withTransaction
import dev.kento.core.text.tr
import dev.kento.data.db.Attachment
import dev.kento.data.db.Conversation
import dev.kento.data.db.Message
import dev.kento.data.db.Tag
import dev.kento.data.db.UsageEntry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import java.io.Writer
import java.time.Instant

/** A portable transcript, not a backup: no draft, account data, private file path or opaque replay token. */
data class ChatArchive(
    val chat: Conversation,
    val messages: List<Message>,
    val attachments: List<Attachment>,
    val ledger: List<UsageEntry>,
    val folderName: String? = null,
    val tags: List<Tag> = emptyList()
)

/** One snapshot per chat. The leaf, branch edges and per-message costs must agree. */
suspend fun LocalMedia.archive(id: String, includeBranches: Boolean): ChatArchive = database.withTransaction {
    val chats = database.chats()
    val chat = checkNotNull(chats.conversation(id))
    check(!chat.temporary)
    val path = if (includeBranches) null else chats.pathIds(id).toSet()
    val messages = chats.allMessages(id).filter { path == null || it.id in path }
    val files = database.media().sentInChat(id).filter { path == null || it.messageId in path }
    val ledger = if (includeBranches) database.ledger().forChat(id) else emptyList()
    ChatArchive(chat, messages, files, ledger, dao.exportedFolderName(id), dao.exportedTags(id))
}

/** One chat at a time, so a batch does not need the whole history in memory. */
suspend fun LocalMedia.writeChats(writer: Writer, ids: List<String>, json: Boolean, thoughts: Boolean,
    sources: Boolean, secrets: List<String>) {
    if (json) writer.append("{\"format\":\"kento.chat\",\"version\":1,\"chats\":[")
    ids.distinct().forEachIndexed { i, id ->
        currentCoroutineContext().ensureActive()
        if (i > 0) writer.append(if (json) "," else "\n\n---\n\n")
        val snapshot = archive(id, includeBranches = json)
        writer.append(if (json) snapshot.json(secrets).toString() else snapshot.markdown(secrets, thoughts, sources))
    }
    if (json) writer.append("]}")
}

private fun String.redacted(secrets: List<String>): String =
    secrets.fold(this) { text, key -> if (key.isBlank()) text else text.replace(key, tr("[скрыто]")) }

private fun JsonElement.redacted(secrets: List<String>): JsonElement = when (this) {
    is JsonArray -> JsonArray(map { it.redacted(secrets) })
    // Never rewrite schema field names for an unusually short user key (e.g. "id").
    is JsonObject -> JsonObject(mapValues { (_, value) -> value.redacted(secrets) })
    is JsonPrimitive -> if (isString) JsonPrimitive(content.redacted(secrets)) else this
}

private fun payload(content: String): JsonElement =
    if (content.isBlank()) JsonNull else runCatching { Json.parseToJsonElement(content) }.getOrElse { JsonPrimitive(content) }

/** Explicit, versioned field list. A new internal Room column cannot accidentally enter a shared file. */
fun ChatArchive.json(secrets: List<String>): JsonElement = buildJsonObject {
    put("id", chat.id); put("title", chat.title); put("updatedAt", chat.updatedAt)
    put("leafId", chat.leafId); put("pinned", chat.pinned); put("archived", chat.archived)
    put("assistantId", chat.assistantId); put("connectionId", chat.connectionId); put("modelId", chat.modelId)
    put("folderId", chat.folderId); put("memoryMode", chat.memoryMode)
    put("folderName", folderName)
    putJsonArray("tags") {
        for (tag in tags) addJsonObject { put("id", tag.id); put("name", tag.name) }
    }
    putJsonArray("messages") {
        for (m in messages) addJsonObject {
            put("id", m.id); put("parentId", m.parentId); put("role", m.role); put("state", m.state)
            put("text", m.text); put("thoughts", m.thoughts); put("createdAt", m.createdAt)
            put("model", m.model); put("connectionId", m.connectionId); put("issue", m.issue)
            put("imageGeneration", m.imageGeneration)
            put("sources", payload(m.sources)); put("research", payload(m.research)); put("usage", payload(m.usage))
            put("toolLog", payload(m.toolLog)); put("ttftMs", m.ttftMs); put("genMs", m.genMs)
            put("promptTokens", m.promptTokens); put("promptEstimate", m.promptEstimate)
            put("contextWindow", m.contextWindow)
        }
    }
    putJsonArray("attachments") {
        for (a in attachments) addJsonObject {
            put("id", a.id); put("messageId", a.messageId); put("name", a.name); put("mime", a.mime)
            put("bytes", a.bytes); put("hash", a.hash); put("origin", a.origin); put("includeOcr", a.includeOcr)
        }
    }
    putJsonArray("usageLedger") {
        for (row in ledger) addJsonObject {
            put("id", row.id); put("at", row.at); put("messageId", row.messageId)
            put("connectionId", row.connectionId); put("modelId", row.modelId); put("kind", row.kind)
            put("usage", payload(row.usage)); put("priceSource", row.priceSource)
        }
    }
}.redacted(secrets)

/** Use a single-line heading even if an imported file name or a generated title contains newlines. */
private fun String.heading() = replace('\r', ' ').replace('\n', ' ').replace("<", "&lt;").replace(">", "&gt;")

fun ChatArchive.markdown(secrets: List<String>, thoughts: Boolean, sources: Boolean): String = buildString {
    appendLine("# " + chat.title.heading().ifBlank { "Kento" })
    appendLine()
    appendLine("${Instant.ofEpochMilli(chat.updatedAt)} · ${chat.id.heading()}")
    val labels = listOfNotNull(folderName?.heading()) + tags.map { "#" + it.name.heading() }
    if (labels.isNotEmpty()) appendLine(labels.joinToString(" · "))
    val files = attachments.groupBy { it.messageId }
    for (message in messages) {
        val role = if (message.role == "user") tr("Пользователь") else "Kento"
        val model = message.model.takeIf(String::isNotBlank)?.let { " · " + it.heading() }.orEmpty()
        val at = message.createdAt.takeIf { it > 0 }?.let { " · " + Instant.ofEpochMilli(it) }.orEmpty()
        appendLine()
        appendLine("## $role$model$at")
        appendLine()
        if (thoughts && message.thoughts.isNotBlank()) {
            appendLine("**" + tr("Рассуждения") + "**")
            appendLine()
            message.thoughts.lineSequence().forEach { appendLine("> $it") }
            appendLine()
        }
        appendLine(message.text)
        if (message.issue.isNotBlank()) appendLine("> " + message.issue.heading())
        for (file in files[message.id].orEmpty()) appendLine("- " + file.name.heading() + " (" + file.mime.heading() + ")")
        if (sources && message.sources.isNotBlank()) {
            appendLine()
            appendLine("**" + tr("Источники") + "**")
            appendLine()
            message.sourceList().forEach { source -> appendLine("- " + source.title.heading() + ": " + source.url.heading()) }
        }
    }
}.redacted(secrets)
