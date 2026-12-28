package io.yamsergey.dta.sidekick.network.store

import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Feature 081 (A7): the journal's segment files read, and nothing else. It never creates, renames,
 * truncates or deletes a file and never writes one, so it can read the files of an app that is not
 * running (the sidecar's recorded run) or of one that is, next to its writer. [NetworkStore] reads
 * its own journal through it, so a page is the same page on both sides.
 *
 * A cursor is `<segment>:<line>`, as in [JournalPage.next]. A last line without its newline is a
 * line the writer has not finished: it is not counted and the next page reads it again. A segment
 * that is gone while it is read (eviction deletes whole segments) is named in [Page.lost]; the page
 * goes on with the next one.
 *
 * @param isEvicted tells whether an entry id was evicted (its records are skipped).
 * @param lineCounts lines per segment index, kept by the caller when it writes; filled here when missing.
 */
class JournalReader internal constructor(
    private val segments: File,
    private val isEvicted: (String) -> Boolean = { false },
    private val lineCounts: MutableMap<Int, Int> = HashMap(),
) {
    /** One page of records in write order; [lost] are the segments that vanished while it was read. */
    class Page(val records: List<NetworkEntry>, val next: String, val end: Boolean, val lost: List<Int> = emptyList())

    /** The segment files in order, the file name's number first. */
    fun segmentFiles(): List<File> =
        segments.listFiles()?.filter { indexOf(it) != null }?.sortedBy { indexOf(it) } ?: emptyList()

    /** Records after [after] (null: from the start), at most [limit]. */
    fun page(after: String?, limit: Int): Page {
        val (fromSegment, fromLine) = after?.let(::parseCursor) ?: (0 to 0)
        val records = ArrayList<NetworkEntry>()
        val lost = ArrayList<Int>()
        var next = after ?: "0:0"
        var end = true
        for (file in segmentFiles()) {
            val index = indexOf(file) ?: continue
            if (index < fromSegment) continue
            val skip = if (index == fromSegment) fromLine else 0
            var line = 0
            var full = false
            try {
                val unfinished = endsWithoutNewline(file)
                file.bufferedReader().use { reader ->
                    var text = reader.readLine()
                    while (text != null) {
                        val following = reader.readLine()
                        val last = following == null
                        if (line < skip) { line++; text = following; continue }
                        if (records.size >= limit) { full = true; break }
                        val entry = if (text.isBlank()) null else runCatching { DtaJson.decodeFromString(EntryRecord.serializer(), text).entry }.getOrNull()
                        // The writer is in the middle of this line: leave it for the next page.
                        if (last && unfinished && entry == null) break
                        line++
                        if (entry != null && !isEvicted(entry.id)) records += entry
                        text = following
                    }
                }
            } catch (_: IOException) {
                lost += index
                next = "${index + 1}:0"
                continue
            }
            next = "$index:$line"
            if (full) { end = false; break }
        }
        return Page(records, next, end, lost)
    }

    /**
     * Every finished line in write order with where it stands, one at a time: a reader that keeps an index never holds the
     * history. A last line without its newline is left out; returns the segments that vanished while they were read.
     */
    fun scan(onLine: (segment: File, offset: Long, length: Int, text: String) -> Unit): List<Int> {
        val lost = ArrayList<Int>()
        val line = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        for (file in segmentFiles()) {
            try {
                line.reset()
                var start = 0L
                var at = 0L
                file.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        var from = 0
                        for (i in 0 until n) {
                            if (buffer[i] != '\n'.code.toByte()) continue
                            line.write(buffer, from, i - from)
                            if (line.size() > 0) onLine(file, start, line.size(), line.toString("UTF-8"))
                            line.reset()
                            from = i + 1
                            start = at + i + 1
                        }
                        line.write(buffer, from, n - from)
                        at += n
                    }
                }
            } catch (_: IOException) {
                indexOf(file)?.let { lost += it }
            }
        }
        return lost
    }

    /** The record [scan] gave at [offset] of [segment]; null when the segment is gone or the line cannot be read. */
    fun recordAt(segment: File, offset: Long, length: Int): NetworkEntry? = try {
        val bytes = ByteArray(length)
        RandomAccessFile(segment, "r").use { f ->
            f.seek(offset)
            f.readFully(bytes)
        }
        runCatching { DtaJson.decodeFromString(EntryRecord.serializer(), String(bytes, Charsets.UTF_8)).entry }.getOrNull()
    } catch (_: IOException) {
        null
    }

    /** Whether the state file says [id] was evicted. */
    fun gone(id: String): Boolean = isEvicted(id)

    /** How many lines follow [cursor]. */
    fun linesAfter(cursor: String, files: List<File> = segmentFiles()): Int {
        val (atSegment, atLine) = parseCursor(cursor)
        return files.sumOf { file ->
            val index = indexOf(file) ?: return@sumOf 0
            if (index < atSegment) return@sumOf 0
            val lines = lineCounts.getOrPut(index) { runCatching { file.bufferedReader().useLines { it.count() } }.getOrDefault(0) }
            if (index == atSegment) (lines - atLine).coerceAtLeast(0) else lines
        }
    }

    private fun endsWithoutNewline(file: File): Boolean = RandomAccessFile(file, "r").use { f ->
        val length = f.length()
        if (length == 0L) return false
        f.seek(length - 1)
        f.read() != '\n'.code
    }

    private fun indexOf(file: File): Int? = SEGMENT.matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull()

    companion object {
        private val SEGMENT = Regex("""seg-(\d+)\.jsonl""")

        /** A cursor as `<segment>:<line>`. */
        fun parseCursor(cursor: String): Pair<Int, Int> {
            val parts = cursor.split(':')
            val segment = parts.getOrNull(0)?.toIntOrNull()
            val line = parts.getOrNull(1)?.toIntOrNull()
            if (segment == null || line == null) throw InvalidParamsException("unknown journal cursor '$cursor'")
            return segment to line
        }

        /**
         * The reader of the history stored under [root] (`segments/` and `state.json`), by what the
         * state file says is evicted. It reads the files as they are and writes none; null when the
         * directory holds no history.
         */
        fun open(root: File): Opened? {
            val segments = File(root, "segments").takeIf { it.isDirectory } ?: return null
            val state = runCatching { DtaJson.decodeFromString(StoreState.serializer(), File(root, "state.json").readText()) }.getOrNull()
            val watermark = state?.evictedThrough.orEmpty()
            val evicted = { id: String ->
                val colon = id.lastIndexOf(':')
                val n = if (colon < 0) null else id.substring(colon + 1).toLongOrNull()
                n != null && (watermark[id.substring(0, colon)] ?: -1L) >= n
            }
            return Opened(state?.journalId, JournalReader(segments, evicted), state?.evicted ?: 0, state?.archivedOnly.orEmpty(), state?.latestRun)
        }
    }

    /**
     * A reader with what its state file names: the journal id (null when there is no state file), the entries [evicted]
     * by the size limit and those removed after a computer archived them ([archivedOnly], by that computer's id), and the
     * process run that wrote to it last ([latestRun]), which may have recorded nothing.
     */
    class Opened(val journalId: String?, val reader: JournalReader, val evicted: Int = 0, val archivedOnly: Map<String, Int> = emptyMap(), val latestRun: String? = null)
}
