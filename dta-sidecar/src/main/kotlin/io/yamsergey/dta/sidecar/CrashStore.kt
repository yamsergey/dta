package io.yamsergey.dta.sidecar

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/** One recorded crash. */
class Crash(val timeMs: Long, val text: String)

/** The last [keep] crashes of the sidecar's process, one file each under [dir]. Never throws: it runs while the process is dying. */
class CrashStore(private val dir: File, private val keep: Int = 5, private val now: () -> Long = System::currentTimeMillis) {
    @Synchronized
    fun record(threadName: String, error: Throwable) {
        try {
            dir.mkdirs()
            val t = now()
            val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
            var n = 0
            var file = File(dir, "crash-$t.txt")
            while (file.exists()) file = File(dir, "crash-$t-${++n}.txt")
            file.writeText("Time: $t\nThread: $threadName\n\n$trace")
            files().drop(keep).forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    fun all(): List<Crash> = files().mapNotNull { f ->
        runCatching { Crash(f.name.removePrefix("crash-").substringBefore('.').substringBefore('-').toLong(), f.readText()) }.getOrNull()
    }

    fun last(): Crash? = all().firstOrNull()

    /** Newest first: by time in the name, then by the suffix of a same-millisecond crash. */
    private fun files(): List<File> =
        dir.listFiles { f -> f.name.startsWith("crash-") && f.name.endsWith(".txt") }.orEmpty()
            .sortedWith(compareByDescending<File> { it.name.removePrefix("crash-").substringBefore('.').substringBefore('-').toLongOrNull() ?: 0L }
                .thenByDescending { it.name.removePrefix("crash-").substringBefore('.').substringAfter('-', "0").toIntOrNull() ?: 0 })
}
