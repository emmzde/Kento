package dev.kento.data.db

import androidx.room.*
import dev.kento.core.text.tr
import kotlinx.coroutines.flow.Flow
import java.util.UUID

// The same recursive walk backs the visible conversation and the text sent to the model.
// Restrict each step to the same chat and an older parent. A bad import cannot make this recurse forever.
private const val path = """WITH RECURSIVE branch(id, parentId) AS (
    SELECT m.id, m.parentId FROM messages m JOIN chats c ON c.leafId=m.id AND c.id=m.chatId WHERE c.id=:chat
    UNION ALL
    SELECT p.id, p.parentId FROM messages p JOIN branch b ON b.parentId=p.id WHERE p.chatId=:chat AND p.id<b.id
) """
private const val selected = "FROM messages WHERE chatId=:chat AND id IN (SELECT id FROM branch)"
private const val contextRows = selected + " AND (role='user' OR (state IN ('done','stopped') AND text!=''))"

@Dao
abstract class ChatDao {
    @Query("SELECT * FROM chats WHERE temporary=0 AND (leafId IS NOT NULL OR title!='') ORDER BY pinned DESC, updatedAt DESC")
    abstract fun history(): Flow<List<Conversation>>
    @Query("SELECT * FROM usage_ledger WHERE at>=:since")
    abstract fun spending(since: Long = SpendingPeriod.of(System.currentTimeMillis()).month): Flow<List<UsageEntry>>
    @Query("SELECT * FROM usage_ledger WHERE chatId=:chat ORDER BY at")
    abstract suspend fun expenses(chat: String): List<UsageEntry>
    @Query("""SELECT usage FROM usage_ledger WHERE chatId=:chat AND messageId=:reply AND kind IN ('chat','tool')
        ORDER BY at DESC, rowid DESC""")
    abstract fun replyRounds(chat: String, reply: Long): Flow<List<String>>
    @Query("SELECT * FROM chats WHERE id=:chat")
    abstract fun observeChat(chat: String): Flow<Conversation?>
    @Query("SELECT * FROM chats WHERE id=:chat")
    abstract suspend fun conversation(chat: String): Conversation?
    @Query("SELECT * FROM messages WHERE chatId=:chat ORDER BY id")
    abstract suspend fun allMessages(chat: String): List<Message>
    @Query("SELECT * FROM messages WHERE chatId=:chat AND id=:id")
    abstract suspend fun message(chat: String, id: Long): Message?
    @Query("SELECT id, parentId FROM messages WHERE chatId=:chat ORDER BY id")
    abstract fun nodes(chat: String): Flow<List<BranchNode>>
    @Query("SELECT id, parentId FROM messages WHERE chatId=:chat ORDER BY id")
    protected abstract suspend fun graph(chat: String): List<BranchNode>
    @Query(path + "SELECT id FROM branch ORDER BY id DESC")
    abstract suspend fun pathIds(chat: String): List<Long>
    @Query("UPDATE chats SET pinned=:pinned WHERE id=:chat AND temporary=0")
    abstract suspend fun pin(chat: String, pinned: Boolean)
    @Query("UPDATE chats SET title=:title WHERE id=:chat")
    abstract suspend fun rename(chat: String, title: String)
    @Query("SELECT COUNT(*) FROM messages WHERE chatId=:chat AND role='user'")
    abstract suspend fun questions(chat: String): Int
    @Query("SELECT id FROM chats WHERE temporary=0 AND archived=0 ORDER BY updatedAt DESC LIMIT 1")
    abstract suspend fun latest(): String?
    @Query("DELETE FROM chats WHERE temporary=1")
    abstract suspend fun purgeTemporary()
    @Query("DELETE FROM chats WHERE id=:chat AND temporary=1")
    abstract suspend fun discardTemporary(chat: String): Int
    @Query("UPDATE chats SET archived=:value WHERE id=:chat AND temporary=0")
    abstract suspend fun archive(chat: String, value: Boolean)
    @Query("UPDATE chats SET memoryMode=:mode WHERE id=:chat AND temporary=0")
    abstract suspend fun memoryMode(chat: String, mode: String)
    @Query("UPDATE chats SET connectionId=:connectionId, modelId=:modelId, assistantId=:assistantId WHERE id=:chat")
    abstract suspend fun choose(chat: String, connectionId: String, modelId: String, assistantId: String)

    @Query(path + "SELECT * " + selected + " ORDER BY id DESC LIMIT :limit")
    abstract fun recent(chat: String, limit: Int): Flow<List<Message>>
    @Query(path + "SELECT * " + contextRows + " ORDER BY id DESC LIMIT :limit")
    abstract suspend fun context(chat: String, limit: Int = 20): List<Message>
    @Query(path + "SELECT COUNT(*) " + contextRows)
    abstract suspend fun contextSize(chat: String): Int
    @Query(path + "SELECT * " + contextRows + " AND id>:after ORDER BY id DESC")
    abstract suspend fun contextSince(chat: String, after: Long): List<Message>
    @Query(path + "SELECT * FROM chat_summaries WHERE chatId=:chat AND upToMessageId IN (SELECT id FROM branch)")
    abstract suspend fun summary(chat: String): ChatSummary?
    @Upsert protected abstract suspend fun upsertSummary(summary: ChatSummary)
    @Transaction
    open suspend fun saveSummary(summary: ChatSummary) {
        if (summary.upToMessageId in pathIds(summary.chatId)) upsertSummary(summary)
    }
    @Query("UPDATE messages SET promptTokens=:tokens, promptEstimate=:estimate WHERE id=:id")
    abstract suspend fun setPrompt(id: Long, tokens: Int, estimate: Int)
    @Query(path + "SELECT promptTokens AS tokens, promptEstimate AS estimate " + selected + " AND promptTokens>0 AND promptEstimate>0 ORDER BY id DESC LIMIT 1")
    abstract suspend fun lastPrompt(chat: String): PromptSize?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun ensureChat(chat: Conversation)
    @Insert protected abstract suspend fun insert(message: Message): Long
    @Query("UPDATE chats SET updatedAt=:now, leafId=:leaf WHERE id=:chat")
    protected abstract suspend fun touch(chat: String, leaf: Long, now: Long = System.currentTimeMillis())
    @Query("UPDATE messages SET toolLog=:toolLog WHERE id=:id")
    abstract suspend fun setToolLog(id: Long, toolLog: String)
    @Query("""UPDATE messages SET ttftMs=:ttft, genMs=:duration, contextWindow=:window,
        replay=:replay, connectionId=:connection, model=:model WHERE id=:id""")
    abstract suspend fun metrics(id: Long, ttft: Long, duration: Long, window: Int, replay: String,
        connection: String, model: String)
    @Query("UPDATE messages SET text = :text, thoughts = :thoughts, state = :state, issue = :issue WHERE id = :id")
    abstract suspend fun checkpoint(id: Long, text: String, thoughts: String, state: String, issue: String = "")
    @Query("UPDATE messages SET sources = :sources WHERE id = :id")
    abstract suspend fun setSources(id: Long, sources: String)
    @Query("UPDATE messages SET research = :research WHERE id = :id")
    abstract suspend fun setResearch(id: Long, research: String)
    @Query("SELECT usage FROM messages WHERE id = :id")
    protected abstract suspend fun usageOf(id: Long): String?
    @Query("UPDATE messages SET usage = :usage WHERE id = :id")
    protected abstract suspend fun setUsage(id: Long, usage: String)
    /** Adds what a request cost to the reply that caused it (a retried reply keeps what its earlier tries cost). */
    @Transaction
    open suspend fun addUsage(id: Long, usage: dev.kento.data.net.Usage) {
        if (usage.requests == 0) return
        setUsage(id, (dev.kento.data.net.Usage.decode(usageOf(id).orEmpty()) + usage).encode())
    }
    @Query("SELECT * FROM messages WHERE chatId=:chat AND id=(SELECT parentId FROM messages WHERE id=:reply AND chatId=:chat) AND role='user'")
    abstract suspend fun promptFor(chat: String, reply: Long): Message
    @Query("UPDATE messages SET state=:state, issue=:issue WHERE id=:reply AND state='active'")
    abstract suspend fun endActive(reply: Long, state: String, issue: String = "")
    @Query("UPDATE messages SET state='active' WHERE chatId=:chat AND id=:id AND role='assistant' AND state='stopped' AND text='' AND thoughts=''")
    abstract suspend fun activateEdit(chat: String, id: Long): Int
    @Query("UPDATE messages SET state = 'stopped' WHERE state = 'active'")
    abstract suspend fun recoverInterrupted()
    @Query("DELETE FROM chats WHERE id = :id")
    protected abstract suspend fun deleteChat(id: String)
    // Facts the user deleted stay as text-less tombstones, so they are not saved again from another chat.
    @Query("""DELETE FROM memory_entries WHERE edited=0 AND deleted=0 AND EXISTS (
        SELECT 1 FROM memory_sources s JOIN messages m ON m.id=s.messageId WHERE s.entryId=memory_entries.id AND m.chatId=:chat
    ) AND NOT EXISTS (
        SELECT 1 FROM memory_sources s JOIN messages m ON m.id=s.messageId WHERE s.entryId=memory_entries.id AND m.chatId!=:chat
    )""")
    protected abstract suspend fun purgeMemoriesFrom(chat: String)
    @Transaction open suspend fun delete(id: String) {
        purgeMemoriesFrom(id)
        deleteChat(id)
        dropUnusedTags()
        dropUnusedFolders()
    }
    /** Several chats in one transaction: either all of them go, or none. */
    @Transaction open suspend fun deleteAll(ids: Collection<String>) {
        ids.forEach { purgeMemoriesFrom(it); deleteChat(it) }
        dropUnusedTags()
        dropUnusedFolders()
    }

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE chatId=:chat AND state='active')")
    protected abstract suspend fun busy(chat: String): Boolean

    /** Editing never consumes the current composer draft or overwrites data from a different branch. */
    @Transaction
    open suspend fun edit(chat: String, id: Long, text: String, model: String, connectionId: String = ""): Long? {
        if (busy(chat) || text.isBlank() || id !in pathIds(chat)) return null
        val original = message(chat, id)?.takeIf { it.role == "user" } ?: return null
        val user = insert(Message(chatId = chat, role = "user", text = text, parentId = original.parentId))
        val next = insert(Message(chatId = chat, role = "assistant", parentId = user, model = model,
            connectionId = connectionId, state = "stopped"))
        touch(chat, next)
        return next
    }

    /** Retry and comparison share the same invariant: every answer points at the original user prompt. */
    @Transaction
    open suspend fun retryBranch(chat: String, reply: Long, model: String, connectionId: String = ""): Long? {
        if (busy(chat) || reply !in pathIds(chat)) return null
        val original = message(chat, reply)?.takeIf { it.role == "assistant" } ?: return null
        val user = original.parentId?.let { message(chat, it) }?.takeIf { it.role == "user" } ?: return null
        val next = insert(Message(chatId = chat, role = "assistant", parentId = user.id, model = model,
            connectionId = connectionId, imageGeneration = original.imageGeneration, state = "active"))
        touch(chat, next)
        return next
    }

    @Transaction
    open suspend fun compare(chat: String, question: Long, models: List<Pair<String, String>>): List<Long> {
        require(models.size in 2..3 && models.distinct().size == models.size)
        require(!busy(chat) && question in pathIds(chat) && message(chat, question)?.role == "user")
        val replies = models.map { (connection, model) ->
            insert(Message(chatId = chat, role = "assistant", parentId = question, model = model,
                connectionId = connection, state = "active"))
        }
        touch(chat, replies.first())
        return replies
    }

    @Transaction
    open suspend fun selectBranch(chat: String, messageId: Long): Boolean {
        if (busy(chat)) return false
        val leaf = Branches(graph(chat)).latestBelow(messageId) ?: return false
        touch(chat, leaf)
        return true
    }

    @Query("DELETE FROM messages WHERE chatId=:chat AND id IN (:ids)")
    protected abstract suspend fun deleteNodes(chat: String, ids: List<Long>)
    @Query("DELETE FROM chat_summaries WHERE chatId=:chat AND NOT EXISTS (SELECT 1 FROM messages WHERE chatId=:chat AND id=upToMessageId)")
    protected abstract suspend fun dropOrphanSummary(chat: String)
    @Query("SELECT DISTINCT entryId FROM memory_sources WHERE messageId IN (:ids)")
    protected abstract suspend fun linkedFacts(ids: List<Long>): List<Long>
    @Query("""DELETE FROM memory_entries WHERE id IN (:ids) AND edited=0 AND deleted=0
        AND NOT EXISTS (SELECT 1 FROM memory_sources WHERE entryId=memory_entries.id)""")
    protected abstract suspend fun dropOrphanFacts(ids: List<Long>)

    /** The UI confirms a fork, not a chat deletion. Never remove the last available option with this action. */
    @Transaction
    open suspend fun deleteBranch(chat: String, id: Long): Boolean {
        if (busy(chat) || id !in pathIds(chat)) return false
        val graph = Branches(graph(chat))
        val replacement = graph.replacementFor(id) ?: return false
        val doomed = graph.descendants(id).chunked(450)
        val facts = doomed.flatMap { linkedFacts(it) }.distinct()
        touch(chat, replacement)
        doomed.forEach { deleteNodes(chat, it) }
        dropOrphanSummary(chat)
        facts.chunked(450).forEach { dropOrphanFacts(it) }
        return true
    }

    @Query("""SELECT m.chatId AS chatId, m.text AS text, m.id AS messageId FROM message_search f JOIN messages m ON m.id=f.rowid
        JOIN chats c ON c.id=m.chatId WHERE c.temporary=0 AND message_search MATCH :query AND m.text!=''
        ORDER BY m.id DESC LIMIT 400""")
    abstract suspend fun searchText(query: String): List<ChatHit>

    @Query("UPDATE attachments SET messageId=:message WHERE chatId=:chat AND messageId IS NULL")
    protected abstract suspend fun bindDraft(chat: String, message: Long)

    @Transaction
    open suspend fun start(chatId: String, input: String, model: String, imageGeneration: Boolean = false,
        connectionId: String = "", assistantId: String = ""): Long {
        check(!busy(chatId)) { "A reply is already being generated for this chat" }
        val now = System.currentTimeMillis()
        val title = draftTitle(input).ifBlank { tr("Вложения") }
        val current = conversation(chatId)
        if (current == null) ensureChat(Conversation(chatId, title, now))
        else if (current.leafId == null) rename(chatId, title)
        if (!imageGeneration) choose(chatId, connectionId, model, assistantId)
        val user = insert(Message(chatId = chatId, role = "user", text = input, parentId = current?.leafId))
        bindDraft(chatId, user)
        val reply = insert(Message(chatId = chatId, role = "assistant", state = "active", model = model,
            imageGeneration = imageGeneration, parentId = user, connectionId = connectionId))
        touch(chatId, reply, now)
        return reply
    }

    @Query("SELECT * FROM folders ORDER BY name COLLATE NOCASE")
    abstract fun folders(): Flow<List<Folder>>
    @Query("SELECT * FROM tags ORDER BY name COLLATE NOCASE")
    abstract fun tags(): Flow<List<Tag>>
    @Query("SELECT * FROM chat_tags")
    abstract fun chatTags(): Flow<List<ChatTag>>
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun addFolders(rows: List<Folder>)
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun addTags(rows: List<Tag>)
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun linkTags(rows: List<ChatTag>)
    @Query("SELECT * FROM folders")
    protected abstract suspend fun allFolders(): List<Folder>
    @Query("SELECT * FROM tags")
    protected abstract suspend fun allTags(): List<Tag>
    @Query("DELETE FROM chat_tags WHERE chatId=:chat")
    protected abstract suspend fun clearTags(chat: String)
    @Query("UPDATE chats SET folderId=:folder WHERE id=:chat")
    protected abstract suspend fun setFolder(chat: String, folder: String?)
    @Query("DELETE FROM tags WHERE NOT EXISTS (SELECT 1 FROM chat_tags WHERE tagId=tags.id)")
    protected abstract suspend fun dropUnusedTags()
    @Query("DELETE FROM folders WHERE NOT EXISTS (SELECT 1 FROM chats WHERE folderId=folders.id)")
    protected abstract suspend fun dropUnusedFolders()

    @Transaction
    open suspend fun restoreLabels(folders: List<Folder>, tags: List<Tag>, links: List<ChatTag>) {
        addFolders(folders)
        addTags(tags)
        linkTags(links)
    }

    @Transaction
    open suspend fun organize(chat: String, folder: String, tags: List<String>) {
        if (conversation(chat)?.temporary != false) return
        val folderName = folder.trim().take(80)
        val group = if (folderName.isEmpty()) null else allFolders().find { it.name.equals(folderName, true) }
            ?: Folder(UUID.randomUUID().toString(), folderName).also { addFolders(listOf(it)) }
        setFolder(chat, group?.id)
        val existing = allTags().associateBy { it.name.lowercase() }
        val labels = tags.map { it.trim().removePrefix("#").trim().take(48) }.filter(String::isNotEmpty)
            .distinctBy { it.lowercase() }.take(24)
            .map { existing[it.lowercase()] ?: Tag(UUID.randomUUID().toString(), it) }
        addTags(labels)
        clearTags(chat)
        linkTags(labels.map { ChatTag(chat, it.id) })
        dropUnusedTags()
        dropUnusedFolders()
    }
}

data class ChatHit(val chatId: String, val text: String, val messageId: Long)
data class PromptSize(val tokens: Int, val estimate: Int)

/** Placeholder until the model names the chat: the first line, cut at a word boundary. */
internal fun draftTitle(input: String): String {
    val line = input.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty).orEmpty()
    if (line.length <= 48) return line
    val cut = line.take(48)
    val space = cut.lastIndexOf(' ')
    return (if (space >= 24) cut.take(space) else cut).trimEnd(',', ';', ':', '-', ' ') + "…"
}
