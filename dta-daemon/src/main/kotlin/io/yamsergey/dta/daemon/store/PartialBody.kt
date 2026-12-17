package io.yamsergey.dta.daemon.store

import java.io.File
import java.io.InputStream

/**
 * A body being copied from the app in pieces (feature 069). It collects until it is whole; a lost
 * link resumes from [size]. The medium decides how it is kept on disk.
 */
interface PartialBody {
    /** How many bytes of the body are held; the next piece starts there. */
    val size: Long

    fun append(bytes: ByteArray)

    /** What is held, from the start. */
    fun input(): InputStream

    fun delete()
}

/** D-315: the store a partial body was kept in is no longer the one its epoch is written to ("Keep on disk" was turned): copy it again there. */
class PartialMovedException : Exception("the body's store was switched while it was copied")

/** A partial body as one plain file (history on disk). */
class FilePartialBody(private val file: File) : PartialBody {
    override val size: Long get() = file.length()

    override fun append(bytes: ByteArray) {
        OwnerOnlyFiles.mkdirs(file.parentFile)
        if (!file.exists()) runCatching { java.nio.file.Files.createFile(file.toPath(), java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))) }
        java.io.FileOutputStream(file, true).use { it.write(bytes) }
    }

    override fun input(): InputStream = file.inputStream()

    override fun delete() {
        file.delete()
    }
}
