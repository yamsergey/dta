package io.yamsergey.dta.sidecar.bridge

import java.io.File

/** What a capture left: when, on which screen, and the reason when it failed (then there is no tree). */
class CaptureMeta(val id: String, val takenAtMs: Long, val activity: String?, val error: String?,
    /** What the capture does not hold and why ("a system dialog was over the app"). */
    val note: String? = null)

/**
 * The captures of the Layout screen (feature 081, data model): one folder per capture under the app's `no_backup/dta/sidecar/captures/`
 * holding `meta`, `tree.json` and `screen.png`. The last [keep] are kept; older ones are deleted, and [deleted] says how many went.
 * Written by the bridge (the app's process), read by the sidecar's screen (its own process): plain files, each written whole before
 * its folder gets its `meta`, so a reader never sees a half-written capture.
 */
class CaptureStore(private val dir: File, private val keep: Int = 5) {
    /** How many captures were deleted so far to stay within [keep]; kept in the folder, as the sidecar's process reads it. */
    val deleted: Int get() = File(dir, DELETED).takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: 0

    @Synchronized
    fun save(takenAtMs: Long, activity: String?, treeJson: String?, png: ByteArray?, error: String?, note: String? = null): String {
        dir.mkdirs()
        var id = "%013d".format(takenAtMs)
        var n = 0
        while (File(dir, id).exists()) id = "%013d-%d".format(takenAtMs, ++n)
        val folder = File(dir, id).also { it.mkdirs() }
        treeJson?.let { File(folder, TREE).writeText(it) }
        png?.let { File(folder, PNG).writeBytes(it) }
        val meta = StringBuilder().append("takenAtMs=").append(takenAtMs).append('\n')
        activity?.let { meta.append("activity=").append(it.replace('\n', ' ')).append('\n') }
        error?.let { meta.append("error=").append(it.replace('\n', ' ')).append('\n') }
        note?.let { meta.append("note=").append(it.replace('\n', ' ')).append('\n') }
        File(folder, META_TMP).writeText(meta.toString())
        File(folder, META_TMP).renameTo(File(folder, META))
        prune()
        return id
    }

    private fun prune() {
        val all = list()
        val old = all.drop(keep)
        if (old.isEmpty()) return
        old.forEach { File(dir, it.id).deleteRecursively() }
        val count = deleted + old.size
        File(dir, "$DELETED.tmp").writeText(count.toString())
        File(dir, "$DELETED.tmp").renameTo(File(dir, DELETED))
    }

    /** Newest first. */
    fun list(): List<CaptureMeta> =
        (dir.listFiles { f -> f.isDirectory } ?: emptyArray()).sortedByDescending { it.name }.mapNotNull { meta(it.name) }

    fun meta(id: String): CaptureMeta? {
        val file = File(File(dir, id), META)
        if (!file.isFile) return null
        val values = file.readLines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) } }.toMap()
        return CaptureMeta(id, values["takenAtMs"]?.toLongOrNull() ?: 0L, values["activity"], values["error"], values["note"])
    }

    fun tree(id: String): String? = File(File(dir, id), TREE).takeIf { it.isFile }?.readText()

    fun png(id: String): File? = File(File(dir, id), PNG).takeIf { it.isFile }

    private companion object {
        const val META = "meta"
        const val META_TMP = "meta.tmp"
        const val TREE = "tree.json"
        const val PNG = "screen.png"
        const val DELETED = "deleted"
    }
}
