package dev.kento.data.backup

import dev.kento.data.memory.MemorySnapshot
import dev.kento.data.settings.decodeBook
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.*

/** Enforce the same archive limits on export and import. Never extract paths supplied by the archive. */
@OptIn(ExperimentalSerializationApi::class)
internal object BackupZip {
    private const val MAX_COUNT = 10_000
    private const val MAX_JSON = 48L * 1024 * 1024
    private const val MAX_SETTINGS = 6L * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val names = setOf("manifest.json", "chats.json", "memory.json", "settings.json", "metadata.json")

    fun write(records: BackupRecords, media: File, output: OutputStream) {
        val manifest = BackupManifest(2, System.currentTimeMillis(), records.chats.size,
            records.chats.sumOf { it.messages.size }, records.files().count())
        if (manifest.files > MAX_COUNT - names.size) throw BackupSizeException()
        records.validate(manifest)
        ZipOutputStream(output).use { zip ->
            val budget = JsonBudget(zip)
            budget.add("manifest.json", manifest)
            budget.add("chats.json", records.chats)
            budget.add("memory.json", requireNotNull(records.memory))
            budget.add("settings.json", requireNotNull(records.book))
            budget.add("metadata.json", records.metadata)
            var remaining = MAX_EXPANDED - budget.used
            for (file in records.files()) {
                zip.putNextEntry(ZipEntry("media/" + file.id))
                val size = File(media, file.id).inputStream().use { it.copyBounded(zip, minOf(MAX_MEDIA, remaining)) }
                check(size == file.bytes)
                remaining -= size
                zip.closeEntry()
            }
        }
    }

    private class JsonBudget(val zip: ZipOutputStream) : OutputStream() {
        var used = 0L
        var limit = MAX_JSON
        override fun write(b: Int) {
            if (++used > limit) throw BackupSizeException()
            zip.write(b)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            used += len
            if (used > limit) throw BackupSizeException()
            zip.write(b, off, len)
        }
        inline fun <reified T> add(name: String, value: T) {
            limit = if (name == "settings.json") minOf(MAX_JSON, used + MAX_SETTINGS) else MAX_JSON
            zip.putNextEntry(ZipEntry(name))
            json.encodeToStream(value, this)
            zip.closeEntry()
        }
    }

    // Both legacy and v2 writers use a single standard ZIP with no comment. Bound the directory
    // before ZipFile opens it, so a directory of millions of tiny entries cannot fill the heap.
    private fun count(file: File): Int = RandomAccessFile(file, "r").use { input ->
        val start = input.length() - 22
        require(start >= 0)
        input.seek(start)
        val end = ByteBuffer.wrap(ByteArray(22).also { input.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
        require(end.int == 0x06054b50 && end.int == 0)
        val count = end.short.toInt() and 0xffff
        if (count > MAX_COUNT) throw BackupSizeException()
        require(count > 0 && count == (end.short.toInt() and 0xffff))
        val size = end.int
        require(size in 1..4_000_000 && end.int.toLong() + size == start && end.short.toInt() == 0)
        count
    }

    fun read(archive: File, staging: File): BackupRecords {
        val expected = count(archive)
        val seen = hashSetOf<String>()
        val hashes = hashMapOf<String, String>()
        var remaining = MAX_EXPANDED
        var jsonLeft = MAX_JSON
        ZipFile(archive).use { zip ->
            require(zip.size() == expected)
            for (entry in zip.entries()) {
                val name = entry.name
                require(seen.add(name) && !entry.isDirectory && entry.size >= 0)
                val isMedia = name.startsWith("media/")
                val target = if (isMedia) name.removePrefix("media/").also { require(plainId(it)) }
                    else name.also { require(it in names) }
                val limit = minOf(remaining, when {
                    isMedia -> MAX_MEDIA
                    name == "settings.json" -> minOf(jsonLeft, MAX_SETTINGS)
                    else -> jsonLeft
                })
                if (entry.size > limit) throw BackupSizeException()
                val crc = CRC32()
                val sha = MessageDigest.getInstance("SHA-256")
                val size = CheckedInputStream(zip.getInputStream(entry), crc).use { checked ->
                    val input = if (isMedia) DigestInputStream(checked, sha) else checked
                    File(staging, target).outputStream().use { input.copyBounded(it, limit) }
                }
                require(entry.size == size && entry.crc == crc.value)
                if (isMedia) hashes[target] = sha.digest().joinToString("") { "%02x".format(it) }
                else jsonLeft -= size
                remaining -= size
            }
        }
        require(seen.size == expected)
        val manifest = readJson<BackupManifest>(staging, "manifest.json")
        require(manifest.format == 1 || manifest.format == 2)
        if (manifest.format == 2) require(seen.containsAll(names))
        val rows = readJson<List<BackupChat>>(staging, "chats.json")
        val memory = if ("memory.json" in seen) readJson<MemorySnapshot>(staging, "memory.json") else null
        val book = if ("settings.json" in seen) decodeBook(File(staging, "settings.json").readText()) else null
        val metadata = if (manifest.format == 2) readJson<BackupMetadata>(staging, "metadata.json") else BackupMetadata()
        val records = BackupRecords(if (manifest.format == 1) rows.map { it.linear() } else rows, memory, book, metadata)
        records.validate(manifest)
        fun verified(file: BackupFile): BackupFile {
            val digest = hashes.remove(file.id)
            if (digest == null && manifest.format == 1) return file
            require(digest != null && File(staging, file.id).length() == file.bytes)
            if (file.hash.length == 64) require(digest.equals(file.hash, ignoreCase = true))
            // Older archives may omit the digest. OCR and transcript caches must use the actual bytes.
            return if (file.hash == digest) file else file.copy(hash = digest)
        }
        val validated = records.chats.map { chat -> chat.copy(drafts = chat.drafts.map(::verified),
            messages = chat.messages.map { row ->
                if (row.attachments.isEmpty()) row else row.copy(attachments = row.attachments.map(::verified))
            }) }
        require(hashes.isEmpty())
        return records.copy(chats = validated)
    }

    private inline fun <reified T> readJson(directory: File, name: String): T =
        File(directory, name).inputStream().buffered().use { json.decodeFromStream(it) }
}
