package io.yamsergey.dta.client

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DtaScratchTest {
    @TempDir lateinit var home: File

    private val scratch get() = DtaHome(home).scratch

    private fun aged(f: File, at: Long) { f.writeText("x"); f.setLastModified(at) }

    private fun perms(f: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath()))

    @Test
    fun `the scratch is the tmp folder of the DTA home and nothing is created before it is used`() {
        assertEquals(File(home, "tmp"), scratch.root)
        assertFalse(File(home, "tmp").exists())
    }

    @Test
    fun `files and folders live under the home, owner only`() {
        val f = scratch.file("mcp-bodies", "dta-body-", ".bin")
        val d = scratch.directory("export", "dta-export")
        assertTrue(f.canonicalPath.startsWith(home.canonicalPath + File.separator + "tmp" + File.separator + "mcp-bodies"), f.path)
        assertTrue(d.canonicalPath.startsWith(home.canonicalPath + File.separator + "tmp" + File.separator + "export"), d.path)
        assertTrue(f.name.startsWith("dta-body-") && f.name.endsWith(".bin"))
        assertEquals("rw-------", perms(f))
        assertEquals("rwx------", perms(d))
        assertEquals("rwx------", perms(File(home, "tmp/mcp-bodies")))
        assertEquals("rwx------", perms(File(home, "tmp")))
    }

    @Test
    fun `sweep deletes what is older than a day and keeps what is younger`() {
        val now = System.currentTimeMillis()
        val old = scratch.file("mcp-bodies", "old-").also { it.setLastModified(now - Duration.ofHours(25).toMillis()) }
        val young = scratch.file("mcp-bodies", "young-").also { it.setLastModified(now - Duration.ofHours(23).toMillis()) }
        val oldDir = scratch.directory("export", "dta-export").also {
            aged(File(it, "a"), now - Duration.ofHours(30).toMillis())
            it.setLastModified(now - Duration.ofHours(30).toMillis())
        }
        val mixed = scratch.directory("export", "dta-mixed").also {
            aged(File(it, "old"), now - Duration.ofHours(30).toMillis())
            File(it, "young").writeText("x")
            it.setLastModified(now - Duration.ofHours(30).toMillis())
        }
        val removed = scratch.sweep(nowMs = now)
        assertFalse(old.exists())
        assertTrue(young.exists())
        assertFalse(oldDir.exists(), "an old folder with only old files goes")
        assertTrue(File(mixed, "young").exists() && mixed.exists(), "a folder holding a young file stays")
        assertFalse(File(mixed, "old").exists())
        assertEquals(4, removed)
        assertTrue(File(home, "tmp/mcp-bodies").isDirectory, "the use folders stay")
    }

    @Test
    fun `sweep of a scratch that was never used does nothing`() {
        assertEquals(0, scratch.sweep())
        assertFalse(File(home, "tmp").exists())
    }

    @Test
    fun `sweep removes a link, never what it points at`() {
        val outside = File(home, "outside.txt").also { it.writeText("keep") }
        val link = File(scratch.dir("mcp-bodies"), "link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        Files.setLastModifiedTime(link.toPath(), java.nio.file.attribute.FileTime.fromMillis(0))
        runCatching { java.nio.file.Files.getFileAttributeView(link.toPath(), java.nio.file.attribute.BasicFileAttributeView::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS).setTimes(java.nio.file.attribute.FileTime.fromMillis(0), null, null) }
        scratch.sweep()
        assertTrue(outside.exists())
    }
}
