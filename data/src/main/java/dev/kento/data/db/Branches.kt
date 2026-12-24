package dev.kento.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "folders")
data class Folder(@PrimaryKey val id: String, val name: String)

@Serializable
@Entity(tableName = "tags")
data class Tag(@PrimaryKey val id: String, val name: String)

@Serializable
@Entity(tableName = "chat_tags", primaryKeys = ["chatId", "tagId"], foreignKeys = [
    ForeignKey(entity = Conversation::class, parentColumns = ["id"], childColumns = ["chatId"], onDelete = ForeignKey.CASCADE),
    ForeignKey(entity = Tag::class, parentColumns = ["id"], childColumns = ["tagId"], onDelete = ForeignKey.CASCADE)
], indices = [Index("tagId")])
data class ChatTag(val chatId: String, val tagId: String)

data class BranchNode(val id: Long, val parentId: Long?)

/** A text-free snapshot: a 5,000-message chat can expose all its forks without reading 5,000 replies. */
class Branches(nodes: List<BranchNode>) {
    private val parents = nodes.associate { it.id to it.parentId }
    private val children = nodes.groupBy({ it.parentId }, { it.id })

    fun alternatives(id: Long): List<Long> =
        if (id in parents) children[parents[id]].orEmpty().takeIf { it.size > 1 }.orEmpty() else emptyList()

    /** Selecting a sibling restores the most recently created leaf below that sibling, never a cousin. */
    fun latestBelow(id: Long): Long? {
        if (id !in parents) return null
        return descendants(id).maxOrNull()
    }

    /** Iterative rather than recursive: very long histories must not overflow the JVM stack. */
    fun descendants(id: Long): Set<Long> {
        if (id !in parents) return emptySet()
        val seen = linkedSetOf<Long>()
        val queue = ArrayDeque<Long>()
        queue.add(id)
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (seen.add(next)) children[next]?.let(queue::addAll)
        }
        return seen
    }

    fun replacementFor(id: Long): Long? {
        val options = alternatives(id)
        val i = options.indexOf(id)
        return if (i < 0) null else latestBelow(options[if (i == 0) 1 else i - 1])
    }
}
