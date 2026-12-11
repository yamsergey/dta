package io.yamsergey.dta.daemon.store

import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 076 A2: bodies of the session store are encrypted in chunks; the address is the plaintext's SHA-256. */
class EncryptedBodyStoreTest {
    @TempDir
    lateinit var dir: File

    private val key = SessionKey.generate()
    private val chunk = 64 * 1024
    private val tag = 16
    private val header = 5 + 12

    private fun store(k: SessionKey = key) = EncryptedBodyStore(File(dir, "bodies"), k)
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun fileOf(sha: String) = File(dir, "bodies/${sha.take(2)}/$sha")
    private fun bytes(n: Int, seed: Int = 1) = Random(seed).nextBytes(n)
    private fun BodyStore.read(sha: String) = open(sha)!!.use { it.readBytes() }

    @Test
    fun `a body comes back as it went in, at the sizes around a chunk`() {
        val s = store()
        for (n in listOf(0, 1, chunk - 1, chunk, chunk + 1, 3 * chunk, 3 * chunk + 17)) {
            val plain = bytes(n, n)
            val stored = s.put(ByteArrayInputStream(plain))
            assertEquals(sha(plain), stored.sha256, "the address is the plaintext's hash ($n bytes)")
            assertEquals(n.toLong(), stored.bytes)
            assertContentEquals(plain, s.read(stored.sha256), "$n bytes")
        }
        assertNull(s.open("0".repeat(64)))
    }

    @Test
    fun `the file holds no plaintext and is bigger by the nonce and tags only`() {
        val plain = ByteArray(3 * chunk) { "SEEDBODY076".toByteArray()[it % 11] }
        val stored = store().put(ByteArrayInputStream(plain))
        val file = fileOf(stored.sha256)
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("SEEDBODY076"))
        assertEquals(header + plain.size + 3 * tag.toLong(), file.length())
        assertEquals(setOf(java.nio.file.attribute.PosixFilePermission.OWNER_READ, java.nio.file.attribute.PosixFilePermission.OWNER_WRITE), java.nio.file.Files.getPosixFilePermissions(file.toPath()))
    }

    @Test
    fun `the same content is stored once, whatever the nonce`() {
        val s = store()
        val plain = bytes(100_000)
        val a = s.put(ByteArrayInputStream(plain))
        val b = s.put(ByteArrayInputStream(plain))
        assertEquals(a, b)
        assertEquals(1, File(dir, "bodies").walkTopDown().count { it.isFile })
    }

    @Test
    fun `a body is refused with another key`() {
        val stored = store().put(ByteArrayInputStream(bytes(1000)))
        assertFailsWith<IOException> { store(SessionKey.generate()).read(stored.sha256) }
    }

    @Test
    fun `a body cut at a chunk, cut inside one, with a chunk swapped or a byte flipped is refused`() {
        val s = store()
        val stored = s.put(ByteArrayInputStream(bytes(3 * chunk + 100)))
        val file = fileOf(stored.sha256)
        val original = file.readBytes()
        fun check(what: String, damaged: ByteArray) {
            file.writeBytes(damaged)
            assertFailsWith<IOException>(what) { s.read(stored.sha256) }
        }
        val full = chunk + tag
        check("cut after a whole chunk", original.copyOf(header + 2 * full))
        check("cut inside a chunk", original.copyOf(original.size - 5))
        check("cut to the header", original.copyOf(header))
        val swapped = original.copyOf()
        System.arraycopy(original, header + full, swapped, header, full)
        System.arraycopy(original, header, swapped, header + full, full)
        check("two chunks swapped", swapped)
        val flipped = original.copyOf().also { it[header + 10] = (it[header + 10].toInt() xor 1).toByte() }
        check("a byte flipped", flipped)
        val appended = original + ByteArray(full)
        check("a chunk added after the end", appended)
        file.writeBytes(original)
        assertEquals(3 * chunk + 100, s.read(stored.sha256).size, "the intact file reads")
    }

    @Test
    fun `a partial body resumes from its last whole chunk after a torn tail`() {
        val plain = bytes(3 * chunk + 5_000)
        val file = File(dir, "partial/x")
        val first = EncryptedPartialBody(file, key)
        // Arrives in pieces that do not match chunks.
        var at = 0
        while (at < 2 * chunk + 1000) { val n = minOf(30_000, 2 * chunk + 1000 - at); first.append(plain.copyOfRange(at, at + n)); at += n }
        assertEquals((2 * chunk + 1000).toLong(), first.size, "size counts what was appended")
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(String(plain.copyOf(16), Charsets.ISO_8859_1)))
        // The link is lost: the tail still in memory is gone. A torn write follows a crash.
        RandomAccessFile(file, "rw").use { it.setLength(it.length() - 7) }
        val resumed = EncryptedPartialBody(file, key)
        assertEquals(chunk.toLong(), resumed.size, "only whole chunks are kept: the cut chunk is dropped")
        assertEquals(header + (chunk + tag).toLong(), file.length(), "the torn tail is removed from the file")
        resumed.append(plain.copyOfRange(chunk, plain.size))
        assertEquals(plain.size.toLong(), resumed.size)
        assertContentEquals(plain, resumed.input().use { it.readBytes() })
        // The whole body then goes to the body store, addressed by the plaintext.
        val stored = store().put(resumed.input())
        assertEquals(sha(plain), stored.sha256)
        resumed.delete()
        assertFalse(file.exists())
    }

    @Test
    fun `a partial body with a chunk flipped or reordered is not resumed past it`() {
        val plain = bytes(3 * chunk)
        val file = File(dir, "partial/y")
        EncryptedPartialBody(file, key).also { it.append(plain) }
        val original = file.readBytes()
        val full = chunk + tag
        original[header + full + 3] = (original[header + full + 3].toInt() xor 1).toByte()
        file.writeBytes(original)
        assertEquals(chunk.toLong(), EncryptedPartialBody(file, key).size, "kept up to the chunk before the damage")
    }

    @Test
    fun `a partial body written with another key is not kept`() {
        val file = File(dir, "partial/z")
        EncryptedPartialBody(file, key).append(bytes(2 * chunk))
        assertEquals(0L, EncryptedPartialBody(file, SessionKey.generate()).size)
    }

    @Test
    fun `a plain partial body appends and reads as a file`() {
        val file = File(dir, "partial/p")
        val p = FilePartialBody(file)
        p.append(byteArrayOf(1, 2, 3)); p.append(byteArrayOf(4))
        assertEquals(4L, FilePartialBody(file).size)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), p.input().use { it.readBytes() })
        p.delete()
        assertTrue(!file.exists())
    }
}
