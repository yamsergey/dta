package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.EntryKind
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
    private val cap: Int = MAX_INDEXED,
) {
    /** How many whole entries were decoded from the files through this object (what tests bound). */
    @Volatile var decodedEntries = 0
        private set

    /** One page: [more] entries are left after it; [next] continues it; [lost] segments vanished while reading (said, not hidden). */
    class Page(val entries: List<NetworkEntry>, val total: Int, val next: String?, val more: Int, val lost: List<Int> = emptyList())

    private val index: RecordedIndex by lazy { reader?.let { RecordedIndex.of(root, it, cap) } ?: RecordedIndex.EMPTY }

    /** Entries the files hold, those not indexed here among them. */
    val stored: Int get() = index.slots.size + index.left

    /** Older entries the files hold that this view does not read: it indexes the newest [cap] only. */
    val notRead: Int get() = index.left

    /** Segments that vanished while they were read. */
    val lost: List<Int> get() = index.lost

    /** How many entries [walk] gives from the first. */
    fun count(links: Boolean): Int = if (links) index.slots.size else index.slots.size - index.links

    /**
     * The entries oldest first by when they were made (the order of the app's own list, whatever segment the journal wrote
     * them to last), reversed when [newestFirst], after the entry [after]; each decoded as the walk reaches it and not kept.
     * Null when [after] is not among them.
     */
    fun walk(newestFirst: Boolean, links: Boolean, after: String?): Sequence<NetworkEntry>? {
        val slots = index.slots
        val start = if (after == null) {
            if (newestFirst) slots.size - 1 else 0
        } else {
            val at = index.position[after]?.takeIf { links || !slots[it].link } ?: return null
            if (newestFirst) at - 1 else at + 1
        }
        val order = if (newestFirst) start downTo 0 else start until slots.size
        return order.asSequence().map { slots[it] }.filter { links || !it.link }.mapNotNull(::read)
    }

    /** The socket last asked for, with all its messages, while the index does not hold the whole history. */
    private var socket: Pair<String, RecordedIndex.Socket>? = null

    /**
     * The entry [id], an older one than the indexed ones too: what the list leaves out is still on the device, and is
     * found by one pass over it.
     */
    fun entry(id: String): NetworkEntry? {
        index.position[id]?.let { return read(index.slots[it]) }
        if (index.left == 0 || reader == null) return null
        // While a run is being read whole (its HAR), its entries are found without a pass for each.
        val slot = RecordedIndex.cached(root, reader)?.slot(id) ?: socket?.second?.slot(id) ?: RecordedIndex.find(reader, id) ?: return null
        return read(slot)
    }

    /** The first entry's id in first-record order. */
    fun first(links: Boolean): String? = index.slots.firstOrNull { links || !it.link }?.id

    /** When the oldest entry read here was made. */
    fun earliestMs(): Long? = index.slots.firstOrNull()?.let(::read)?.timeMs

    /** The ids of a socket's messages, oldest first. */
    fun messageIds(connectionId: String): List<String> {
        if (index.left == 0 || reader == null) return index.messages[connectionId].orEmpty()
        RecordedIndex.cached(root, reader)?.takeIf { connectionId.substringBeforeLast(':') == it.runId }?.messageIds(connectionId)?.let { return it }
        val stamp = "$connectionId;" + RecordedIndex.stamp(root, reader)
        socket?.takeIf { it.first == stamp }?.let { return it.second.ids }
        return RecordedIndex.socket(reader, connectionId).also { socket = stamp to it }.ids
    }

    /**
     * The latest run of the app, which may have recorded nothing: the one its state file names, or the one of the newest
     * entry when that is later. Empty when neither says.
     */
    fun currentRun(): String =
        listOfNotNull(index.slots.lastOrNull()?.id?.substringBeforeLast(':'), notedRun).maxByOrNull { RecordedIndex.runStart("$it:0") }.orEmpty()

    /** The entries of [currentRun], links aside, oldest first, past the newest [cap] too; each decoded as it is taken. */
    fun latestRunEntries(): Sequence<NetworkEntry> {
        val reader = reader ?: return emptySequence()
        val run = RecordedIndex.run(root, reader, currentRun())
        return (0 until run.size).asSequence().mapNotNull { read(run.slot(it)) }
    }

    /**
     * Every entry of [currentRun] of [kinds], oldest first, past the newest [cap] too, each decoded as the walk reaches it
     * and not kept. Returns how many could not be read (their files changed under the walk).
     */
    fun walkRun(kinds: Set<EntryKind>, each: (NetworkEntry) -> Unit): RunRead {
        val reader = reader ?: return RunRead()
        val run = RecordedIndex.run(root, reader, currentRun())
        var unread = 0
        for (i in 0 until run.size) {
            val kind = when (run.kind(i)) { RecordedIndex.CONNECTION -> EntryKind.WS_CONNECTION; RecordedIndex.MESSAGE -> EntryKind.WS_MESSAGE; else -> EntryKind.HTTP }
            if (kind !in kinds) continue
            val e = read(run.slot(i))
            if (e == null) unread++ else each(e)
        }
        return RunRead(unread, run.lost.size)
    }

    private fun read(slot: RecordedIndex.Slot): NetworkEntry? = reader?.recordAt(slot.segment, slot.offset, slot.length)?.also { decodedEntries++ }

    /** The stored file of one body (`bodies/<runId>_<seq>.<part>`), or null when the app did not keep it. */
    fun bodyFile(id: String, part: io.yamsergey.dta.protocol.network.BodyPart): File? =
        root?.let { File(File(it, "bodies"), "${id.replace(':', '_')}.${part.name.lowercase()}") }?.takeIf { it.isFile }

    /** Entries after [before] (the `next` of the previous page), at most [limit], newest first. */
    fun list(limit: Int, before: String? = null): Page {
        if (reader == null) return Page(emptyList(), 0, null, 0)
        val walk = requireNotNull(walk(newestFirst = true, links = true, after = before)) { "unknown cursor '$before'; it may have been evicted or cleared" }
        val page = walk.take(limit).toList()
        val from = if (before == null) index.slots.size else index.position.getValue(before)
        val left = (from - page.size).coerceAtLeast(0)
        return Page(page, index.slots.size, if (left > 0) page.last().id else null, left, lost)
    }

    /** The app's scripts in run order, rules among them; read-only. */
    fun scripts(): List<StoredScript> = root?.let(::scriptsIn).orEmpty()

    companion object {
        /** The newest entries a recorded view reads; the index costs some hundred bytes each, and the :dta process has little heap. */
        const val MAX_INDEXED = 50_000

        /** The recorded run under [root]; null when the folder holds no network history. */
        fun open(root: File, cap: Int = MAX_INDEXED): RecordedRun? {
            val opened = JournalReader.open(root) ?: return null
            return RecordedRun(opened.journalId, opened.reader, root, opened.evicted, opened.archivedOnly, opened.latestRun, cap)
        }

        /** A run with nothing in it. */
        fun empty(): RecordedRun = RecordedRun(null, null, null)

        /** The persisted scripts under [root] in run order; the script store's load reads and never writes. */
        fun scriptsIn(root: File): List<StoredScript> = ScriptStore(root).load()
    }
}
