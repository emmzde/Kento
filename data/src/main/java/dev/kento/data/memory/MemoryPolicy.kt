package dev.kento.data.memory

import dev.kento.data.db.Conversation
import dev.kento.data.settings.ProfileBook

/** A credential-free snapshot shared by the foreground, the worker and cross-chat recall. */
class MemoryPolicy(book: ProfileBook) {
    private val defaultEnabled = book.memory.enabled
    private val assistants = book.assistants.associate { it.id to it.memoryMode }

    private fun mode(assistantId: String) = if (assistantId.isBlank()) "inherit" else assistants[assistantId] ?: "off"

    /** An absent assistant is not permission to start reading its chats with the global defaults. */
    fun allowed(chat: Conversation?, assistantId: String = chat?.assistantId.orEmpty()): Boolean =
        chat?.memoryEnabled(defaultEnabled, mode(assistantId)) ?: mayRecall(assistantId, "inherit")

    internal fun mayRecall(assistantId: String, chatMode: String): Boolean =
        when (if (chatMode == "inherit") mode(assistantId) else chatMode) {
            "on" -> true
            "off" -> false
            "inherit" -> defaultEnabled
            else -> false
        }
}
