package io.yamsergey.dta.daemon.store

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The chunked cipher of the session store's body files (feature 076, data-model "Encrypted body
 * file"): `magic "DTAB1" | base nonce (12) | chunk*`, a chunk being up to 64 KiB of ciphertext and a
 * 16-byte GCM tag. The nonce of chunk i is the base nonce XOR i; its AAD is i and an end-of-file
 * flag, so a chunk cannot be moved, repeated, or the file cut short without the tag failing.
 */
internal class ChunkCipher(private val key: SecretKey) {
    fun seal(base: ByteArray, index: Long, plain: ByteArray, length: Int, last: Boolean): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, base, index, last).doFinal(plain, 0, length)

    /** Opens a chunk; any failure of the tag is an [IOException] that says nothing about the content. */
    fun open(base: ByteArray, index: Long, block: ByteArray, length: Int, last: Boolean): ByteArray = try {
        cipher(Cipher.DECRYPT_MODE, base, index, last).doFinal(block, 0, length)
    } catch (_: AEADBadTagException) {
        throw IOException("an encrypted body failed its check (chunk $index): it is damaged, cut, or not from this DTA run")
    }

    private fun cipher(mode: Int, base: ByteArray, index: Long, last: Boolean): Cipher {
        val nonce = base.copyOf()
        for (i in 0 until 8) nonce[nonce.size - 1 - i] = (nonce[nonce.size - 1 - i].toInt() xor ((index ushr (8 * i)) and 0xff).toInt()).toByte()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(ByteArray(9).also { aad ->
                for (i in 0 until 8) aad[i] = (index ushr (56 - 8 * i)).toByte()
                aad[8] = if (last) 1 else 0
            })
        }
    }

    companion object {
        val MAGIC = "DTAB1".toByteArray()
        const val NONCE = 12
        const val HEADER = 5 + NONCE
        const val CHUNK = 64 * 1024
        const val TAG = 16
        const val BLOCK = CHUNK + TAG
        private const val TAG_BITS = 128
        val random = SecureRandom()

        fun newBase() = ByteArray(NONCE).also { random.nextBytes(it) }
    }
}

/**
 * Bodies of the session store (feature 076 R3): a [FileBodyStore] whose files are encrypted. The
 * address stays the SHA-256 of the plaintext, computed while encrypting, so a body is stored once
 * whatever the nonce.
 */
class EncryptedBodyStore(root: File, key: SessionKey, remover: DirRemover = DirRemover()) : FileBodyStore(root, remover) {
    private val cipher = ChunkCipher(key.bodyKey())

    override fun write(input: InputStream, temp: File): Pair<String, Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        val base = ChunkCipher.newBase()
        var total = 0L
        temp.outputStream().buffered().use { out ->
            out.write(ChunkCipher.MAGIC)
            out.write(base)
            var cur = ByteArray(ChunkCipher.CHUNK)
            var next = ByteArray(ChunkCipher.CHUNK)
            var n = input.readNBytes(cur, 0, ChunkCipher.CHUNK)
            var index = 0L
            while (true) {
                // A chunk is the last when nothing follows it; the one after is read first to know.
                val m = if (n == ChunkCipher.CHUNK) input.readNBytes(next, 0, ChunkCipher.CHUNK) else 0
                val last = m == 0
                digest.update(cur, 0, n)
                total += n
                out.write(cipher.seal(base, index++, cur, n, last))
                if (last) break
                cur = next.also { next = cur }
                n = m
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } to total
    }

    override fun read(file: File): InputStream = DecryptingStream(file.inputStream().buffered(), cipher, whole = null)
}

/** Reads chunks of an encrypted body, failing with an [IOException] at the first chunk that does not verify. */
internal class DecryptingStream(private val input: InputStream, private val cipher: ChunkCipher, private val whole: Long?) : InputStream() {
    private val base: ByteArray
    private var current: ByteArray?
    private var index = 0L
    private var plain = ByteArray(0)
    private var pos = 0
    private var done = false

    init {
        try {
            val head = input.readNBytes(ChunkCipher.HEADER)
            if (head.size < ChunkCipher.HEADER || !head.copyOf(5).contentEquals(ChunkCipher.MAGIC)) throw IOException("not an encrypted body file")
            base = head.copyOfRange(5, ChunkCipher.HEADER)
            current = block()
        } catch (e: IOException) {
            input.close()
            throw e
        }
    }

    private fun block(): ByteArray? {
        val b = input.readNBytes(ChunkCipher.BLOCK)
        return when {
            b.isEmpty() -> null
            b.size < ChunkCipher.TAG -> throw EOFException("an encrypted body is cut inside a chunk")
            else -> b
        }
    }

    private fun fill(): Boolean {
        if (done) return false
        // [whole] is the number of chunks of a partial body, none of which is last.
        val cur = if (whole != null && index >= whole) null else current
        if (cur == null) {
            if (whole != null) { done = true; return false }
            throw EOFException("an encrypted body has no last chunk: it is cut")
        }
        val next = if (whole != null) { if (index + 1 < whole) block() else null } else block()
        val last = whole == null && next == null
        plain = cipher.open(base, index, cur, cur.size, last)
        pos = 0
        index++
        current = next
        if (last) done = true
        return true
    }

    override fun read(): Int {
        while (pos >= plain.size) if (!fill()) return -1
        return plain[pos++].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (pos >= plain.size) if (!fill()) return -1
        val n = minOf(len, plain.size - pos)
        System.arraycopy(plain, pos, b, off, n)
        pos += n
        return n
    }

    override fun close() = input.close()
}

/**
 * A partial body of the session store in the chunked format, every chunk full (64 KiB) and none
 * marked last. Pieces are collected in memory until a chunk is whole, then written; a chunk is on
 * disk whole or not at all. A cut or damaged tail chunk, or a file of another key, is dropped when
 * the file is opened, and the copy resumes from the last whole chunk; the pieces held in memory are
 * fetched again.
 */
class EncryptedPartialBody(private val file: File, key: SessionKey) : PartialBody {
    private val cipher = ChunkCipher(key.bodyKey())
    private var base: ByteArray = ByteArray(0)
    private var whole = 0L
    private var tail = ByteArray(0)

    init {
        if (file.isFile) scan()
    }

    /** Counts the chunks that verify, in order, and cuts the file after them. */
    private fun scan() {
        val ok = runCatching {
            RandomAccessFile(file, "rw").use { f ->
                val head = ByteArray(ChunkCipher.HEADER)
                if (f.length() < ChunkCipher.HEADER) return@use false
                f.readFully(head)
                if (!head.copyOf(5).contentEquals(ChunkCipher.MAGIC)) return@use false
                base = head.copyOfRange(5, ChunkCipher.HEADER)
                val block = ByteArray(ChunkCipher.BLOCK)
                var n = 0L
                while (f.length() >= ChunkCipher.HEADER + (n + 1) * ChunkCipher.BLOCK) {
                    f.seek(ChunkCipher.HEADER + n * ChunkCipher.BLOCK)
                    f.readFully(block)
                    if (runCatching { cipher.open(base, n, block, block.size, false) }.isFailure) break
                    n++
                }
                whole = n
                f.setLength(ChunkCipher.HEADER + n * ChunkCipher.BLOCK)
                n > 0
            }
        }.getOrDefault(false)
        if (!ok) { whole = 0; file.delete() }
    }

    override val size: Long get() = whole * ChunkCipher.CHUNK + tail.size

    override fun append(bytes: ByteArray) {
        tail += bytes
        if (tail.size < ChunkCipher.CHUNK) return
        OwnerOnlyFiles.mkdirs(file.parentFile)
        if (!file.exists()) {
            base = ChunkCipher.newBase()
            runCatching { Files.createFile(file.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) }
            file.outputStream().use { it.write(ChunkCipher.MAGIC); it.write(base) }
        }
        java.io.FileOutputStream(file, true).use { out ->
            var at = 0
            while (tail.size - at >= ChunkCipher.CHUNK) {
                out.write(cipher.seal(base, whole++, tail.copyOfRange(at, at + ChunkCipher.CHUNK), ChunkCipher.CHUNK, false))
                at += ChunkCipher.CHUNK
            }
            tail = tail.copyOfRange(at, tail.size)
        }
    }

    override fun input(): InputStream {
        val kept = tail
        if (whole == 0L) return ByteArrayInputStream(kept)
        return java.io.SequenceInputStream(DecryptingStream(file.inputStream().buffered(), cipher, whole), ByteArrayInputStream(kept))
    }

    override fun delete() {
        whole = 0
        tail = ByteArray(0)
        file.delete()
    }
}
