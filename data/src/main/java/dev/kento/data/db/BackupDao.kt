package dev.kento.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import dev.kento.data.backup.*
import java.util.UUID

/** All queries in this snapshot use the same Room transaction, never the current branch alone. */
@Dao
abstract class BackupDao {
    @Query("SELECT * FROM chats WHERE temporary=0 ORDER BY updatedAt DESC")
    internal abstract suspend fun chats(): List<Conversation>
    @Query("SELECT id FROM chats WHERE temporary=1")
    internal abstract suspend fun temporaryIds(): List<String>
    @Query("SELECT * FROM messages WHERE chatId=:chat ORDER BY id")
    internal abstract suspend fun messages(chat: String): List<Message>
    @Query("SELECT * FROM attachments WHERE chatId=:chat ORDER BY rowid")
    internal abstract suspend fun attachments(chat: String): List<Attachment>
    @Query("SELECT * FROM chat_summaries WHERE chatId=:chat")
    internal abstract suspend fun summary(chat: String): ChatSummary?
    @Query("SELECT * FROM folders WHERE id IN (SELECT folderId FROM chats WHERE temporary=0)")
    internal abstract suspend fun folders(): List<Folder>
    @Query("SELECT * FROM tags WHERE id IN (SELECT tagId FROM chat_tags JOIN chats ON chatId=chats.id WHERE temporary=0)")
    internal abstract suspend fun tags(): List<Tag>
    @Query("SELECT chat_tags.* FROM chat_tags JOIN chats ON chatId=chats.id WHERE temporary=0")
    internal abstract suspend fun links(): List<ChatTag>

    @Query("SELECT EXISTS(SELECT 1 FROM chats WHERE id=:id)")
    protected abstract suspend fun chatExists(id: String): Boolean
    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE id=:id)")
    protected abstract suspend fun messageExists(id: Long): Boolean
    @Query("SELECT EXISTS(SELECT 1 FROM attachments WHERE id=:id)")
    protected abstract suspend fun fileExists(id: String): Boolean
    @Query("UPDATE chats SET leafId=:leaf WHERE id=:chat")
    protected abstract suspend fun selectLeaf(chat: String, leaf: Long)
    @Insert protected abstract suspend fun insert(chat: Conversation)
    @Insert protected abstract suspend fun insert(message: Message): Long
    @Insert protected abstract suspend fun insert(file: Attachment)
    @Insert protected abstract suspend fun insert(summary: ChatSummary)
    @Insert protected abstract suspend fun insert(cursor: MemoryCursor)

    internal class Result(
        val restored: Restored, val messageIds: Map<Long, Long>, val addedChats: Set<String>
    )

    @Transaction
    internal open suspend fun restore(
        chats: List<BackupChat>, place: (BackupFile, String) -> Boolean
    ): Result {
        val ids = mutableMapOf<Long, Long>()
        val added = mutableSetOf<String>()
        var files = 0
        for (chat in chats) {
            if (chatExists(chat.id)) continue
            insert(Conversation(chat.id, chat.title, chat.updatedAt, chat.pinned,
                connectionId = chat.connectionId, modelId = chat.modelId, assistantId = chat.assistantId,
                archived = chat.archived, folderId = chat.folderId, memoryMode = chat.memoryMode))
            added += chat.id
            suspend fun attach(rows: List<BackupFile>, messageId: Long?) {
                for (file in rows) {
                    val id = if (fileExists(file.id)) UUID.randomUUID().toString() else file.id
                    if (!place(file, id)) continue // A legacy ZIP may not contain a previously lost file.
                    insert(Attachment(id, chat.id, messageId, file.name, file.mime, file.bytes, file.hash,
                        file.includeOcr, file.origin))
                    files++
                }
            }
            var previous = 0L
            for (m in chat.messages) {
                val parent = m.parentId?.let(ids::getValue)
                // A collided root can jump beyond the whole old branch. Keep siblings in order as well.
                val keep = m.id > previous && !messageExists(m.id)
                val id = insert(Message(id = if (keep) m.id else 0L, chatId = chat.id, role = m.role,
                    text = m.text, thoughts = m.thoughts, state = if (m.state == "active") "stopped" else m.state,
                    model = m.model, issue = m.issue, imageGeneration = m.imageGeneration, createdAt = m.createdAt,
                    sources = m.sources, usage = m.usage, research = m.research, promptTokens = m.promptTokens,
                    promptEstimate = m.promptEstimate, parentId = parent, connectionId = m.connectionId,
                    replay = m.replay, toolLog = m.toolLog, ttftMs = m.ttftMs, genMs = m.genMs,
                    contextWindow = m.contextWindow))
                check(id > previous && id > (parent ?: 0))
                previous = id
                ids[m.id] = id
                attach(m.attachments, id)
            }
            attach(chat.drafts, null)
            chat.leafId?.let { selectLeaf(chat.id, ids.getValue(it)) }
            chat.summary?.let { insert(ChatSummary(chat.id, ids.getValue(it.upToMessageId), it.text, it.createdAt)) }
            // Do not trigger automatic extraction of an imported archive by a background provider.
            if (previous > 0L) insert(MemoryCursor(chat.id, previous))
        }
        return Result(Restored(added.size, ids.size, files, chats.size - added.size), ids, added)
    }
}
