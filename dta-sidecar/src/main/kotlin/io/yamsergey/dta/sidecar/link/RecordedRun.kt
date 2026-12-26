package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.sidekick.network.script.ScriptStore
import io.yamsergey.dta.sidekick.network.script.StoredScript
import io.yamsergey.dta.sidekick.network.store.JournalReader
import java.io.File

/**
 * What the app recorded, read from its files while it is not running or paused (feature 081): the network
 * history through the sidekick's read-only [JournalReader] and the script store. It never creates, renames or
 * writes a file, so it can read next to a writer. Entries are the latest record of each id, newest first, the
 * order `network_list` answers in.
 *
 * @param root the sidekick's network folder (`noBackupFilesDir/dta/network`).
 */
class RecordedRun private constructor(
    /** Names the journal the files belong to; null when there is no state file. */
    val journalId: String?,
    private val reader: JournalReader?,
    private val root: File?,
    /** Entries the device no longer holds: evicted by the size limit, and removed after a computer (by its id) archived them. */
    val evicted: Int = 0,
    val archivedOnly: Map<String, Int> = emptyMap(),
    private val notedRun: String? = null,
) {
    /** One page: [more] entries are left after it; [next] continues it; [lost] segments vanished while reading (said, not hidden). */
    class Page(val entries: List<NetworkEntry>, val total: Int, val next: String?, val more: Int, val lost: List<Int> = emptyList())

    /**
     * Every entry as it was last recorded, oldest first by when it was made (its run's start, then its number: the order
     * of the app's own list, whatever segment the journal wrote it to last), and the segments that vanished while reading.
     */
    fun all(): Pair<List<NetworkEntry>, List<Int>> {
        val reader = reader ?: return emptyList<NetworkEntry>() to emptyList()
        val latest = LinkedHashMap<String, NetworkEntry>()
        val lost = ArrayList<Int>()
        var cursor: String? = null
        while (true) {
            val page = reader.page(cursor, READ_PAGE)
            page.records.forEach { latest[it.id] = it }
            lost += page.lost
            if (page.end) break
            cursor = page.next
        }
        return latest.values.sortedWith(compareBy({ runStart(it.id) }, { it.id.substringAfterLast(':').toLongOrNull() ?: 0L })) to lost.distinct()
    }

    /**
     * The latest run of the app, which may have recorded nothing: the one its state file names, or the one of the newest
     * of [entries] ([all]'s) when that is later. Empty when neither says.
     */
    fun currentRun(entries: List<NetworkEntry>): String =
        listOfNotNull(entries.lastOrNull()?.runId, notedRun).maxByOrNull { runStart("$it:0") }.orEmpty()

    /** The stored file of one body (`bodies/<runId>_<seq>.<part>`), or null when the app did not keep it. */
    fun bodyFile(id: String, part: io.yamsergey.dta.protocol.network.BodyPart): File? =
        root?.let { File(File(it, "bodies"), "${id.replace(':', '_')}.${part.name.lowercase()}") }?.takeIf { it.isFile }

    /** Entries after [before] (the `next` of the previous page), at most [limit]. */
    fun list(limit: Int, before: String? = null): Page {
        if (reader == null) return Page(emptyList(), 0, null, 0)
        val (recorded, lost) = all()
        val all = recorded.asReversed()
        val start = if (before == null) 0 else {
            val at = all.indexOfFirst { it.id == before }
            require(at >= 0) { "unknown cursor '$before'; it may have been evicted or cleared" }
            at + 1
        }
        val page = all.drop(start).take(limit)
        val left = all.size - start - page.size
        return Page(page, all.size, if (left > 0) page.last().id else null, left.coerceAtLeast(0), lost)
    }

    /** The app's scripts in run order, rules among them; read-only. */
    fun scripts(): List<StoredScript> = root?.let(::scriptsIn).orEmpty()

    companion object {
        private const val READ_PAGE = 500

        /** The start time in an id `r<startMs>-<pid>:<n>`; 0 for an id of another shape, which keeps its place by write order. */
        private fun runStart(id: String): Long = id.substringBeforeLast(':').removePrefix("r").substringBefore('-').toLongOrNull() ?: 0L

        /** The recorded run under [root]; null when the folder holds no network history. */
        fun open(root: File): RecordedRun? {
            val opened = JournalReader.open(root) ?: return null
            return RecordedRun(opened.journalId, opened.reader, root, opened.evicted, opened.archivedOnly, opened.latestRun)
        }

        /** A run with nothing in it. */
        fun empty(): RecordedRun = RecordedRun(null, null, null)

        /** The persisted scripts under [root] in run order; the script store's load reads and never writes. */
        fun scriptsIn(root: File): List<StoredScript> = ScriptStore(root).load()
    }
}
