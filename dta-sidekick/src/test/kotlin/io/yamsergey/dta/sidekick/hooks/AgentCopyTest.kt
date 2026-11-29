package io.yamsergey.dta.sidekick.hooks

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentCopyTest {

    private fun apk(dir: File, content: ByteArray): ZipFile {
        val f = File(dir, "app.apk")
        ZipOutputStream(f.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("lib/arm64-v8a/libdta-agent.so"))
            z.write(content)
            z.closeEntry()
        }
        return ZipFile(f)
    }

    @Test
    fun `the copy is read-only and equals the entry`() {
        val dir = Files.createTempDirectory("agent-copy").toFile()
        val bytes = ByteArray(4096) { it.toByte() }
        apk(dir, bytes).use { zip ->
            val dest = File(dir, "code_cache/dta/libdta-agent.so")
            AgentCopy.copy(zip, zip.getEntry("lib/arm64-v8a/libdta-agent.so"), dest)
            assertFalse(dest.canWrite(), "copy must not be writable")
            assertContentEquals(bytes, dest.readBytes())
        }
    }

    @Test
    fun `a stale read-only copy is replaced`() {
        val dir = Files.createTempDirectory("agent-copy").toFile()
        val dest = File(dir, "code_cache/dta/libdta-agent.so")
        dest.parentFile.mkdirs()
        dest.writeBytes(byteArrayOf(1, 2, 3))
        dest.setReadOnly()
        val bytes = ByteArray(1000) { (it * 7).toByte() }
        apk(dir, bytes).use { zip ->
            AgentCopy.copy(zip, zip.getEntry("lib/arm64-v8a/libdta-agent.so"), dest)
            assertContentEquals(bytes, dest.readBytes())
            assertFalse(dest.canWrite())
        }
    }

    @Test
    fun `an identical read-only copy is kept`() {
        val dir = Files.createTempDirectory("agent-copy").toFile()
        val bytes = ByteArray(1000) { (it * 3).toByte() }
        apk(dir, bytes).use { zip ->
            val entry = zip.getEntry("lib/arm64-v8a/libdta-agent.so")
            val dest = File(dir, "code_cache/dta/libdta-agent.so")
            AgentCopy.copy(zip, entry, dest)
            val stamp = 1_000_000_000L
            dest.setLastModified(stamp)
            AgentCopy.copy(zip, entry, dest)
            assertTrue(dest.lastModified() == stamp, "same size+CRC: not rewritten")
            assertFalse(dest.canWrite())
        }
    }
}
