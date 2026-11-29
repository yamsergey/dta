package io.yamsergey.dta.sidekick.hooks

import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Copies the agent out of the APK; newer Android refuses to load a writable native library. */
internal object AgentCopy {
    fun copy(zip: ZipFile, entry: ZipEntry, dest: File) {
        if (dest.exists()) {
            if (dest.canWrite().not() && dest.length() == entry.size && crc(dest) == entry.crc) return
            dest.setWritable(true)
            dest.delete()
        }
        dest.parentFile?.mkdirs()
        zip.getInputStream(entry).use { input -> dest.outputStream().use { input.copyTo(it) } }
        dest.setReadOnly()
    }

    private fun crc(file: File): Long {
        val crc = CRC32()
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                crc.update(buf, 0, n)
            }
        }
        return crc.value
    }
}
