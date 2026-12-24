package dev.kento.data.backup

import dev.kento.data.db.*
import dev.kento.data.memory.MemorySnapshot
import dev.kento.data.settings.ProfileBook
import kotlinx.serialization.Serializable
import java.util.UUID

/** Defaults on new fields allow a 0.5 or 0.6 archive to decode with the same DTOs. */
@Serializable
internal data class BackupChat(
    val id: String, val title: String, val updatedAt: Long, val pinned: Boolean = false,
    val messages: List<BackupMessage>, val leafId: Long? = null, val connectionId: String = "",
    val modelId: String = "", val assistantId: String = "", val archived: Boolean = false,
    val folderId: String? = null, val memoryMode: String = "inherit",
    val summary: BackupSummary? = null, val drafts: List<BackupFile> = emptyList()
) {
    /** The old format had one chronological path. Never infer branches between different chats. */
    fun linear(): BackupChat {
        val rows = messages.sortedBy { it.id }
        return copy(messages = rows.mapIndexed { i, row -> row.copy(parentId = rows.getOrNull(i - 1)?.id) },
            leafId = rows.lastOrNull()?.id)
    }
}

@Serializable
internal data class BackupSummary(val upToMessageId: Long, val text: String, val createdAt: Long)

@Serializable
internal data class BackupMessage(
    val id: Long, val role: String, val text: String, val thoughts: String = "", val state: String = "done",
    val model: String = "", val issue: String = "", val imageGeneration: Boolean = false,
    val createdAt: Long = 0, val sources: String = "", val attachments: List<BackupFile> = emptyList(),
    val usage: String = "", val research: String = "", val promptTokens: Int = 0, val promptEstimate: Int = 0,
    val parentId: Long? = null, val connectionId: String = "", val replay: String = "", val toolLog: String = "",
    val ttftMs: Long = 0, val genMs: Long = 0, val contextWindow: Int = 0
)

@Serializable
internal data class BackupFile(
    val id: String, val name: String, val mime: String, val bytes: Long, val hash: String,
    val includeOcr: Boolean = false, val origin: String = "user"
)

@Serializable
internal data class BackupManifest(val format: Int, val created: Long, val chats: Int, val messages: Int, val files: Int)

@Serializable
internal data class BackupMetadata(
    val folders: List<Folder> = emptyList(), val tags: List<Tag> = emptyList(),
    val links: List<ChatTag> = emptyList(), val ledger: List<UsageEntry> = emptyList()
)

internal data class BackupRecords(
    val chats: List<BackupChat>, val memory: MemorySnapshot?, val book: ProfileBook?, val metadata: BackupMetadata
) {
    fun files(): Sequence<BackupFile> = chats.asSequence().flatMap { c ->
        c.drafts.asSequence() + c.messages.asSequence().flatMap { it.attachments }
    }

    /** Reject malformed trees and paths before moving a single file or writing to Room. */
    fun validate(manifest: BackupManifest) {
        require(chats.size == manifest.chats && chats.sumOf { it.messages.size } == manifest.messages)
        val chatIds = hashSetOf<String>()
        val messageChats = hashMapOf<Long, String>()
        val folders = metadata.folders.map { it.id }.toSet()
        val tags = metadata.tags.map { it.id }.toSet()
        require(folders.size == metadata.folders.size && tags.size == metadata.tags.size)
        for (chat in chats) {
            require(chat.id.isNotBlank() && chatIds.add(chat.id))
            require(chat.folderId == null || chat.folderId in folders)
            var previous = 0L
            for (row in chat.messages) {
                require(row.id > previous && row.id < Long.MAX_VALUE / 2)
                require(row.role == "user" || row.role == "assistant")
                require(row.parentId == null || messageChats[row.parentId] == chat.id)
                require(messageChats.put(row.id, chat.id) == null)
                previous = row.id
            }
            require(if (chat.messages.isEmpty()) chat.leafId == null else messageChats[chat.leafId] == chat.id)
            chat.summary?.let { require(messageChats[it.upToMessageId] == chat.id) }
        }
        val files = hashSetOf<String>()
        for (file in files()) {
            require(plainId(file.id) && files.add(file.id) && file.bytes in 0..MAX_MEDIA)
            require(file.name.none { it == '/' || it == '\\' || it.isISOControl() })
        }
        require(files.size == manifest.files)
        memory?.let { snapshot ->
            val keys = snapshot.entries.map { it.identity }.toSet()
            require(snapshot.version == 1 && keys.size == snapshot.entries.size)
            require(snapshot.entries.all { it.identity.isNotBlank() && it.kind in setOf("summary", "fact", "outdated") &&
                (it.deleted || it.text.isNotBlank()) })
            require(snapshot.sources.all { it.identity in keys && messageChats[it.messageId] == it.chatId })
        }
        require(metadata.links.all { it.chatId in chatIds && it.tagId in tags })
        require(metadata.ledger.all { it.id.isNotBlank() && (it.messageId == null || messageChats[it.messageId] == it.chatId) })
    }
}

internal const val MAX_MEDIA = 32L * 1024 * 1024
internal fun plainId(id: String) = id.length == 36 && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

/** How many records were actually added. Existing conversations are never overwritten. */
data class Restored(val chats: Int, val messages: Int, val files: Int, val skipped: Int)
