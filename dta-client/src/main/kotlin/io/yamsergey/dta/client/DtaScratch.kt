package io.yamsergey.dta.client

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration

/**
 * The one place DTA keeps short-lived files on the developer's computer: `<DTA home>/tmp/<use>/` (D-179).
 * A body an agent is told to read, a body the plugin shows, an export's scratch folder: anything that can
 * hold an app's traffic or data lives here, never in `java.io.tmpdir`, so deleting the DTA home deletes
 * all of it. Folders and files are readable by their owner only (011 FR-012). Every use removes what it no
 * longer needs; [sweep] removes what was left behind once it is older than a day (the daemon runs it at start
 * and every hour; an agent may still read a file for a while, and the plugin and the MCP server are other
 * processes than the daemon, so nothing younger is ever removed).
 *
 * Nothing is created until a file or folder is asked for.
 */
class DtaScratch(val root: File) {

    /** The folder of one use (`mcp-bodies`, `plugin-bodies`, `export`), owner-only, created on demand. */
    fun dir(use: String): File = ownerOnlyDir(File(root, use))

    /** A new empty owner-only file in [use]'s folder. */
    fun file(use: String, prefix: String, suffix: String = ".bin"): File =
        Files.createTempFile(dir(use).toPath(), prefix, suffix, PosixFilePermissions.asFileAttribute(FILE)).toFile()

    /** A new empty owner-only folder in [use]'s folder; the caller deletes it when done. */
    fun directory(use: String, prefix: String): File =
        Files.createTempDirectory(dir(use).toPath(), prefix, PosixFilePermissions.asFileAttribute(DIR)).toFile()

    /**
     * Removes the files and folders under [root] last changed before [olderThan] ago. A folder goes when its
     * contents are gone and it is old. The use folders themselves stay. Links are removed, never followed.
     * Returns how many entries were removed; one that cannot be removed is skipped.
     */
    fun sweep(olderThan: Duration = MAX_AGE, nowMs: Long = System.currentTimeMillis()): Int {
        val cutoff = nowMs - olderThan.toMillis()
        var removed = 0
        fun old(f: File) = f.lastModified() < cutoff
        fun visit(f: File, keep: Boolean) {
            if (Files.isSymbolicLink(f.toPath())) {
                if (old(f) && f.delete()) removed++
                return
            }
            if (f.isDirectory) {
                // Its age before its old files go: removing them changes its time.
                val wasOld = old(f)
                f.listFiles()?.forEach { visit(it, keep = false) }
                if (!keep && wasOld && f.listFiles().isNullOrEmpty() && f.delete()) removed++
            } else if (old(f) && f.delete()) removed++
        }
        root.listFiles()?.forEach { visit(it, keep = it.isDirectory && !Files.isSymbolicLink(it.toPath())) }
        return removed
    }

    private fun ownerOnlyDir(dir: File): File {
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            runCatching { Files.createDirectories(dir.toPath(), PosixFilePermissions.asFileAttribute(DIR)) }
                .getOrElse { dir.mkdirs() }
        }
        // Whatever the umask, and whatever an older version left: the folder and its parent are the owner's only.
        runCatching { Files.setPosixFilePermissions(dir.toPath(), DIR) }
        runCatching { dir.parentFile?.takeIf { it == root }?.let { Files.setPosixFilePermissions(it.toPath(), DIR) } }
        return dir
    }

    companion object {
        val MAX_AGE: Duration = Duration.ofHours(24)
        val SWEEP_EVERY: Duration = Duration.ofHours(1)
        private val FILE = PosixFilePermissions.fromString("rw-------")
        private val DIR = PosixFilePermissions.fromString("rwx------")
    }
}
