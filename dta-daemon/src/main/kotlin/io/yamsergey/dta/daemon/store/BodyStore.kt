package io.yamsergey.dta.daemon.store

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.DigestInputStream
import java.security.MessageDigest

/** Bodies on the host by content (feature 011, FR-019): one file per distinct body. */
interface BodyStore {
    data class Stored(val sha256: String, val bytes: Long)

    /** Stores the stream's bytes; throws IOException when the host cannot (disk full). */
    fun put(input: InputStream): Stored

    fun open(sha256: String): InputStream?

    /** Removes the body; returns the bytes freed. */
    fun delete(sha256: String): Long

    /** Removes every body: the archive they belonged to was made anew. It may finish later; none is served from then on. */
    fun clear() {}
}

open class FileBodyStore(private val root: File, private val remover: DirRemover = DirRemover()) : BodyStore {
    override fun put(input: InputStream): BodyStore.Stored {
        OwnerOnlyFiles.mkdirs(root)
        val temp = File.createTempFile("body-", ".part", root)
        try {
            val (sha, bytes) = write(input, temp)
            val target = file(sha)
            if (target.isFile) {
                temp.delete()
            } else {
                OwnerOnlyFiles.mkdirs(target.parentFile)
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                runCatching { Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString("rw-------")) }
            }
            return BodyStore.Stored(sha, bytes)
        } finally {
            temp.delete()
        }
    }

    /** Writes the stream to [temp]; returns the SHA-256 of what it held (the body's address) and its length. */
    protected open fun write(input: InputStream, temp: File): Pair<String, Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = DigestInputStream(input, digest).use { stream -> temp.outputStream().use { stream.copyTo(it) } }
        return digest.digest().joinToString("") { "%02x".format(it) } to bytes
    }

    /** The body held in [file], as it was put. */
    protected open fun read(file: File): InputStream = file.inputStream()

    override fun open(sha256: String): InputStream? = file(sha256).takeIf { it.isFile }?.let(::read)

    override fun delete(sha256: String): Long {
        val f = file(sha256)
        val size = f.length()
        return if (f.delete()) size else 0
    }

    override fun clear() {
        remover.removeLater(root)
    }

    private fun file(sha: String) = File(root, "${sha.take(2)}/$sha")
}
