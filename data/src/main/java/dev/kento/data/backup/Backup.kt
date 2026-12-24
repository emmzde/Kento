package dev.kento.data.backup

import androidx.room.withTransaction
import dev.kento.data.db.*
import dev.kento.data.media.LocalMedia
import dev.kento.data.memory.MemorySnapshot
import dev.kento.data.settings.ProfileBook
import dev.kento.data.settings.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Password-less copies are standard ZIPs. Encrypted copies never write a plaintext ZIP on export. */
class Backup(private val db: KentoDb, private val media: LocalMedia, private val settings: SettingsStore) {
    suspend fun save(openOutput: () -> OutputStream) = save(null, openOutput)

    suspend fun save(password: CharArray?, openOutput: () -> OutputStream) = withContext(Dispatchers.IO) {
        val book = settings.profiles.first()
        check(!settings.unreadable.value) // Do not export with a partial list of secrets.
        val records = snapshot(book)
        openOutput().buffered().use { output ->
            BackupZip.write(records, media.directory, BackupEnvelope.output(output, password))
        }
    }

    private suspend fun snapshot(book: ProfileBook): BackupRecords {
        val redact = BackupRedactor(book)
        val accounts = redact.settings(book)
        fun Attachment.export() = BackupFile(id, redact.text(name), mime, bytes, hash, includeOcr, origin)
        return db.withTransaction {
            val dao = db.backup()
            val temporary = dao.temporaryIds().toSet()
            val messageChats = hashMapOf<Long, String>()
            val chats = dao.chats().map { chat ->
                val attachments = dao.attachments(chat.id).groupBy { it.messageId }
                val messages = dao.messages(chat.id).map { m ->
                    messageChats[m.id] = chat.id
                    BackupMessage(m.id, m.role, redact.text(m.text), redact.text(m.thoughts), m.state,
                        redact.text(m.model), redact.text(m.issue), m.imageGeneration, m.createdAt,
                        redact.text(m.sources), attachments[m.id].orEmpty().map { it.export() },
                        redact.text(m.usage), redact.text(m.research), m.promptTokens, m.promptEstimate,
                        m.parentId, m.connectionId, redact.text(m.replay), redact.text(m.toolLog),
                        m.ttftMs, m.genMs, m.contextWindow)
                }
                val summary = dao.summary(chat.id)?.takeIf { messageChats[it.upToMessageId] == chat.id }
                    ?.let { BackupSummary(it.upToMessageId, redact.text(it.text), it.createdAt) }
                BackupChat(chat.id, redact.text(chat.title), chat.updatedAt, chat.pinned, messages,
                    chat.leafId ?: messages.lastOrNull()?.id, chat.connectionId, chat.modelId,
                    chat.assistantId, chat.archived, chat.folderId, chat.memoryMode, summary,
                    attachments[null].orEmpty().map { it.export() })
            }
            val snapshot = db.memory().snapshot()
            val excluded = snapshot.sources.filter { it.chatId in temporary }.map { it.identity }.toSet()
            val memory = snapshot.copy(
                entries = snapshot.entries.filterNot { it.identity in excluded }.map {
                    it.copy(text = redact.text(it.text), topic = redact.text(it.topic))
                },
                sources = snapshot.sources.filterNot { it.identity in excluded }
            )
            val chatIds = chats.map { it.id }.toSet()
            val ledger = db.ledger().all().filterNot { it.chatId in temporary }.map { entry ->
                // Deleted branches still count towards spending. Never associate them with a reused message ID.
                entry.copy(chatId = entry.chatId.takeIf { it in chatIds }.orEmpty(),
                    messageId = entry.messageId?.takeIf { messageChats[it] == entry.chatId },
                    modelId = redact.text(entry.modelId), usage = redact.text(entry.usage),
                    priceSource = redact.text(entry.priceSource))
            }
            BackupRecords(chats, memory, accounts, BackupMetadata(
                dao.folders().map { it.copy(name = redact.text(it.name)) },
                dao.tags().map { it.copy(name = redact.text(it.name)) }, dao.links(), ledger
            ))
        }
    }

    suspend fun restore(openInput: () -> InputStream): Restored = restore(null, openInput)

    suspend fun restore(password: CharArray?, openInput: () -> InputStream): Restored = withContext(Dispatchers.IO) {
        val staging = File(media.directory.parentFile, "restore-" + UUID.randomUUID())
        check(staging.mkdir())
        try {
            val archive = File(staging, "archive.zip")
            openInput().use { source ->
                archive.outputStream().buffered().use { destination -> BackupEnvelope.decode(source, destination, password) }
            }
            // The final authentication tag, ZIP integrity, limits and every reference are checked before mutation.
            val records = BackupZip.read(archive, staging)
            archive.delete()
            val current = settings.profiles.first()
            check(!settings.unreadable.value)
            val profiles = records.book?.let { importProfiles(current, it) }
            val chats = profiles?.let { records.chats.map(it::chat) } ?: records.chats
            val moved = mutableListOf<File>()
            withContext(NonCancellable) {
                try {
                    db.withTransaction {
                        val result = db.backup().restore(chats) { file, id ->
                            val source = File(staging, file.id)
                            val target = File(media.directory, id)
                            if (source.isFile) {
                                check(!target.exists() && source.renameTo(target))
                                moved += target
                                true
                            } else false
                        }
                        val extra = records.metadata
                        val folders = chats.filter { it.id in result.addedChats }.mapNotNull { it.folderId }.toSet()
                        val links = extra.links.filter { it.chatId in result.addedChats }
                        val tags = links.map { it.tagId }.toSet()
                        db.chats().restoreLabels(extra.folders.filter { it.id in folders },
                            extra.tags.filter { it.id in tags }, links)
                        val ledger = extra.ledger.filter { it.chatId.isBlank() || it.chatId in result.addedChats }.map {
                            it.copy(connectionId = profiles?.connection(it.connectionId) ?: it.connectionId,
                                messageId = it.messageId?.let(result.messageIds::getValue))
                        }
                        db.ledger().addAll(ledger)
                        records.memory?.let { restoreMemory(it, result) }
                        if (profiles != null && profiles.book != current) {
                            check(!settings.unreadable.value)
                            settings.updateBook {
                                check(it == current) // Do not clobber concurrent edits or a just-entered key.
                                profiles.book
                            }
                        }
                        result.restored
                    }
                } catch (failure: Throwable) {
                    moved.forEach { it.delete() }
                    throw failure
                }
            }
        } finally { staging.deleteRecursively() }
    }

    private suspend fun restoreMemory(snapshot: MemorySnapshot, result: BackupDao.Result) {
        val local = db.memory().snapshot().entries.associateBy { it.identity }
        val entries = snapshot.entries.map { local[it.identity] ?: it }
        val sources = snapshot.sources.mapNotNull { source ->
            val id = result.messageIds[source.messageId] ?: return@mapNotNull null
            source.copy(messageId = id)
        }
        db.memory().restore(MemorySnapshot(1, entries, sources))
    }

    companion object {
        internal fun withoutSecrets(book: ProfileBook) = BackupRedactor(book).settings(book)
        internal fun merge(current: ProfileBook, incoming: ProfileBook) = importProfiles(current, incoming).book

        /** Run once on process startup, before any new restore can start. */
        fun clearInterrupted(media: LocalMedia) {
            media.directory.parentFile?.listFiles()?.filter {
                it.isDirectory && it.name.startsWith("restore-") && plainId(it.name.removePrefix("restore-"))
            }?.forEach { it.deleteRecursively() }
        }
    }
}
