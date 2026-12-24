package dev.kento.data.backup

import java.io.*
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Never include the password, archive data or a provider exception in the journal. */
class BackupPasswordException : IOException()
class BackupSizeException : IOException()

internal const val MAX_EXPANDED = 512L * 1024 * 1024
private const val MAX_ZIP = MAX_EXPANDED + 8L * 1024 * 1024

/** A hard byte limit, including inputs with missing, incorrect or misleading size metadata. */
internal fun InputStream.copyBounded(output: OutputStream, limit: Long): Long {
    val block = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        val count = read(block)
        if (count < 0) return total
        total += count
        if (total > limit) throw BackupSizeException()
        output.write(block, 0, count)
    }
}

/**
 * KENTO2 / 16-byte salt / 8-byte nonce prefix, followed by length-prefixed AES-256-GCM records.
 * Each IV ends in a big-endian, strictly increasing record number; the header is authenticated too.
 * A zero-length final record with its own tag and strict EOF distinguish completion from truncation.
 * Small records bound memory even on providers that buffer all GCM input until authentication.
 */
internal object BackupEnvelope {
    private val magic = "KENTO2".toByteArray()
    private const val BLOCK = 64 * 1024
    private const val TAG = 16
    private const val ROUNDS = 600_000
    private const val MAX_RECORDS = 16_384

    private class Records(private val header: ByteArray, password: CharArray) {
        private val key: SecretKeySpec
        private var sequence = 0
        init {
            require(password.isNotEmpty())
            val specification = PBEKeySpec(password, header.copyOfRange(magic.size, magic.size + 16), ROUNDS, 256)
            try {
                val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(specification).encoded
                key = try { SecretKeySpec(bytes, "AES") } finally { bytes.fill(0) }
            } finally { specification.clearPassword() }
        }

        fun transform(mode: Int, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): ByteArray {
            if (sequence >= MAX_RECORDS) throw BackupSizeException()
            val iv = ByteBuffer.allocate(12).put(header, header.size - 8, 8).putInt(sequence++).array()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(mode, key, GCMParameterSpec(TAG * 8, iv))
            cipher.updateAAD(header)
            return cipher.doFinal(bytes, offset, length)
        }
    }

    fun output(destination: OutputStream, password: CharArray?): OutputStream {
        if (password == null) return destination
        val header = magic + ByteArray(24).also { SecureRandom().nextBytes(it) }
        val records = Records(header, password)
        val sink = DataOutputStream(destination)
        sink.write(header)
        val frames = object : OutputStream() {
            private var closed = false
            private var count = 0L
            override fun write(value: Int) = write(byteArrayOf(value.toByte()))
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                check(!closed)
                count += len
                if (count > MAX_ZIP) throw BackupSizeException()
                var offset = off
                while (offset < off + len) {
                    val size = minOf(BLOCK, off + len - offset)
                    sink.writeInt(size)
                    sink.write(records.transform(Cipher.ENCRYPT_MODE, bytes, offset, size))
                    offset += size
                }
            }
            override fun close() {
                if (closed) return
                closed = true
                sink.use {
                    it.writeInt(0)
                    it.write(records.transform(Cipher.ENCRYPT_MODE, ByteArray(0)))
                }
            }
        }
        return frames.buffered(BLOCK)
    }

    /** The destination must be private staging, never a live app record. Read as ZIP only after this returns. */
    fun decode(source: InputStream, destination: OutputStream, password: CharArray?) {
        val input = DataInputStream(source.buffered())
        input.mark(magic.size)
        val prefix = ByteArray(magic.size).also { input.readFully(it) }
        if (!prefix.contentEquals(magic)) {
            if (password != null) throw BackupPasswordException()
            input.reset()
            input.copyBounded(destination, MAX_ZIP)
            return
        }
        if (password == null || password.isEmpty()) throw BackupPasswordException()
        try {
            val header = prefix + ByteArray(24).also { input.readFully(it) }
            val records = Records(header, password)
            var total = 0L
            while (true) {
                val size = input.readInt()
                if (size !in 0..BLOCK) throw BackupPasswordException()
                total += size
                if (total > MAX_ZIP) throw BackupSizeException()
                val bytes = ByteArray(size + TAG).also { input.readFully(it) }
                val clear = records.transform(Cipher.DECRYPT_MODE, bytes)
                if (size == 0) {
                    if (input.read() != -1) throw BackupPasswordException()
                    return
                }
                destination.write(clear)
            }
        } catch (_: GeneralSecurityException) { throw BackupPasswordException() }
        catch (_: EOFException) { throw BackupPasswordException() }
    }
}
