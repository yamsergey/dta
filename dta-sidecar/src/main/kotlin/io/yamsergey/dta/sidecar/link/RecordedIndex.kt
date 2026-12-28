package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.sidekick.network.store.JournalReader
import kotlinx.serialization.Serializable
import java.io.File
import java.util.TreeSet

/**
 * Where each recorded entry stands in the journal, and nothing of its content (D-409: a history of 200 MB read whole
 * ran the :dta process out of memory). One pass over the lines; the latest record of an id wins; only the newest `cap`
 * entries are kept and the others are counted in [left]. The last index is kept while the files do not change.
 */
internal class RecordedIndex private constructor(
    /** Oldest first by when each entry was made. */
    val slots: List<Slot>,
    val left: Int,
    val lost: List<Int>,
) {
    class Slot(val id: String, val run: Long, val seq: Long, val segment: File, val offset: Long, val length: Int, val link: Boolean, val connectionId: String?)

    /** One socket's messages, oldest first. */
    class Socket(val connectionId: String, private val segments: List<File>, private val seq: LongArray, private val at: LongArray, private val where: LongArray) {
        private val run = connectionId.substringBeforeLast(':')

        val ids: List<String> = object : AbstractList<String>() {
            override val size: Int get() = seq.size
            override fun get(index: Int): String = "$run:${seq[index]}"
        }

        fun slot(id: String): Slot? {
            if (id.substringBeforeLast(':') != run) return null
            val i = java.util.Arrays.binarySearch(seq, id.substringAfterLast(':').toLongOrNull() ?: return null)
            if (i < 0) return null
            return Slot(id, runStart(id), seq[i], segments[(where[i] shr 32).toInt()], at[i], where[i].toInt(), false, connectionId)
        }
    }

    @Serializable
    private class Record(val entry: Head)

    @Serializable
    private class Head(val id: String, val type: String = "", val connectionId: String? = null)

    /**
     * Every entry of one run, links aside, oldest first: its number and place each in arrays (some thirty bytes an entry),
     * so a run of any size is walked whole while the index above keeps only the newest.
     */
    class Run(
        val runId: String, private val segments: List<File>, private val seq: LongArray, private val at: LongArray,
        private val where: LongArray, private val kind: ByteArray, private val socket: IntArray, private val sockets: List<String>,
        val lost: List<Int>,
    ) {
        val size: Int get() = seq.size

        fun kind(i: Int): Byte = kind[i]

        fun slot(i: Int): Slot = Slot("$runId:${seq[i]}", runStart("$runId:0"), seq[i], segments[(where[i] shr 32).toInt()], at[i], where[i].toInt(), false,
            sockets.getOrNull(socket[i]))

        fun slot(id: String): Slot? {
            if (id.substringBeforeLast(':') != runId) return null
            val i = java.util.Arrays.binarySearch(seq, id.substringAfterLast(':').toLongOrNull() ?: return null)
            return if (i < 0) null else slot(i)
        }

        /** The ids of a socket's messages, oldest first; null when the run has none of it. */
        fun messageIds(connectionId: String): List<String>? {
            val n = sockets.indexOf(connectionId).takeIf { it >= 0 } ?: return null
            return (0 until size).filter { socket[it] == n }.map { "$runId:${seq[it]}" }
        }
    }

    val position: Map<String, Int> = HashMap<String, Int>(slots.size * 2).also { map -> slots.forEachIndexed { i, s -> map[s.id] = i } }

    val links: Int = slots.count { it.link }

    /** A socket's message ids, oldest first. */
    val messages: Map<String, List<String>> = HashMap<String, MutableList<String>>().also { map ->
        slots.forEach { s -> s.connectionId?.let { map.getOrPut(it) { ArrayList() } += s.id } }
    }

    companion object {
        val EMPTY = RecordedIndex(emptyList(), 0, emptyList())

        private var last: Pair<String, RecordedIndex>? = null

        const val HTTP: Byte = 0
        const val CONNECTION: Byte = 1
        const val MESSAGE: Byte = 2

        private var lastRun: Pair<String, Run>? = null

        /** The run last read whole, while the files have not changed since. */
        @Synchronized
        fun cached(root: File?, reader: JournalReader): Run? = lastRun?.let { (stamp, run) -> run.takeIf { stamp == "${run.runId};" + stamp(root, reader) } }

        /** Every entry of [runId], in one pass over the files; kept while they do not change. */
        @Synchronized
        fun run(root: File?, reader: JournalReader, runId: String): Run {
            val stamp = "$runId;" + stamp(root, reader)
            lastRun?.takeIf { it.first == stamp }?.let { return it.second }
            lastRun = null
            return buildRun(reader, runId).also { lastRun = stamp to it }
        }

        private fun buildRun(reader: JournalReader, runId: String): Run {
            val mine = "\"$runId:"
            val segments = ArrayList<File>()
            val sockets = ArrayList<String>()
            val socketAt = HashMap<String, Int>()
            var seq = LongArray(1024)
            var at = LongArray(1024)
            var where = LongArray(1024)
            var kind = ByteArray(1024)
            var socket = IntArray(1024)
            var size = 0
            val lost = reader.scan { segment, offset, length, text ->
                if (mine !in text) return@scan
                val head = head(text)?.takeIf { it.type != "link" && it.id.substringBeforeLast(':') == runId } ?: return@scan
                val number = head.id.substringAfterLast(':').toLongOrNull() ?: return@scan
                if (reader.gone(head.id)) return@scan
                if (segments.lastOrNull() != segment) segments += segment
                if (size == seq.size) {
                    seq = seq.copyOf(size * 2); at = at.copyOf(size * 2); where = where.copyOf(size * 2)
                    kind = kind.copyOf(size * 2); socket = socket.copyOf(size * 2)
                }
                seq[size] = number
                at[size] = offset
                where[size] = (segments.lastIndex.toLong() shl 32) or length.toLong()
                kind[size] = when (head.type) { "ws-connection" -> CONNECTION; "ws-message" -> MESSAGE; else -> HTTP }
                socket[size] = if (kind[size] != MESSAGE) -1 else head.connectionId?.let { c -> socketAt.getOrPut(c) { sockets += c; sockets.lastIndex } } ?: -1
                size++
            }
            val order = latestByNumber(seq, size)
            return Run(runId, segments, LongArray(order.size) { seq[order[it]] }, LongArray(order.size) { at[order[it]] }, LongArray(order.size) { where[order[it]] },
                ByteArray(order.size) { kind[order[it]] }, IntArray(order.size) { socket[order[it]] }, sockets, lost)
        }

        /** The records' places by entry number, a later record after an earlier one of the same entry; the latest of each is kept. */
        private fun latestByNumber(seq: LongArray, size: Int): IntArray {
            var sorted = true
            for (i in 1 until size) if (seq[i] <= seq[i - 1]) { sorted = false; break }
            if (sorted) return IntArray(size) { it }
            val byNumber = (0 until size).sortedWith(compareBy<Int> { seq[it] }.thenBy { it })
            return byNumber.filterIndexed { i, r -> i == byNumber.lastIndex || seq[byNumber[i + 1]] != seq[r] }.toIntArray()
        }

        /** Changes whenever the files do. */
        fun stamp(root: File?, reader: JournalReader): String {
            val state = root?.let { File(it, "state.json") }
            return "${state?.lastModified()}:${state?.length()};" + reader.segmentFiles().joinToString(";") { "${it.path}:${it.length()}:${it.lastModified()}" }
        }

        private fun head(text: String): Head? = runCatching { DtaJson.decodeFromString(Record.serializer(), text).entry }.getOrNull()

        /** Where the latest record of [id] stands, indexed or not: one pass that keeps nothing else. */
        fun find(reader: JournalReader, id: String): Slot? {
            if (reader.gone(id)) return null
            val quoted = "\"$id\""
            var found: Slot? = null
            reader.scan { segment, offset, length, text ->
                if (quoted !in text) return@scan
                val head = head(text)?.takeIf { it.id == id } ?: return@scan
                found = slot(head, segment, offset, length)
            }
            return found
        }

        private fun slot(head: Head, segment: File, offset: Long, length: Int) =
            Slot(head.id, runStart(head.id), head.id.substringAfterLast(':').toLongOrNull() ?: 0L, segment, offset, length, head.type == "link", head.connectionId)

        /**
         * Every message of one socket, older than what is indexed among them, in one pass: its number and place each, in
         * arrays (some thirty bytes a message), not an object per entry.
         */
        fun socket(reader: JournalReader, connectionId: String): Socket {
            val quoted = "\"$connectionId\""
            val segments = ArrayList<File>()
            var seq = LongArray(1024)
            var at = LongArray(1024)
            var where = LongArray(1024)
            var size = 0
            reader.scan { segment, offset, length, text ->
                if (quoted !in text) return@scan
                val head = head(text)?.takeIf { it.connectionId == connectionId && it.type != "link" } ?: return@scan
                val number = head.id.substringAfterLast(':').toLongOrNull() ?: return@scan
                if (reader.gone(head.id)) return@scan
                if (segments.lastOrNull() != segment) segments += segment
                if (size == seq.size) { seq = seq.copyOf(size * 2); at = at.copyOf(size * 2); where = where.copyOf(size * 2) }
                seq[size] = number
                at[size] = offset
                where[size] = (segments.lastIndex.toLong() shl 32) or length.toLong()
                size++
            }
            val order = latestByNumber(seq, size)
            return Socket(connectionId, segments, LongArray(order.size) { seq[order[it]] }, LongArray(order.size) { at[order[it]] }, LongArray(order.size) { where[order[it]] })
        }

        /** The start time in an id `r<startMs>-<pid>:<n>`; 0 for an id of another shape. */
        fun runStart(id: String): Long = id.substringBeforeLast(':').removePrefix("r").substringBefore('-').toLongOrNull() ?: 0L

        @Synchronized
        fun of(root: File?, reader: JournalReader, cap: Int): RecordedIndex {
            val stamp = "$cap;" + stamp(root, reader)
            last?.takeIf { it.first == stamp }?.let { return it.second }
            last = null
            return build(reader, cap).also { last = stamp to it }
        }

        private fun build(reader: JournalReader, cap: Int): RecordedIndex {
            val order = TreeSet<Slot>(compareBy<Slot> { it.run }.thenBy { it.seq }.thenBy { it.id })
            val byId = HashMap<String, Slot>()
            var left = 0
            // The newest entry left out: a later record of it, or of an older one, does not bring it back.
            var floor: Slot? = null
            val lost = reader.scan { segment, offset, length, text ->
                val head = head(text) ?: return@scan
                if (reader.gone(head.id)) return@scan
                val slot = slot(head, segment, offset, length)
                val old = byId[head.id]
                if (old != null) order.remove(old) else floor?.let { if (order.comparator().compare(slot, it) <= 0) return@scan }
                order.add(slot)
                byId[head.id] = slot
                if (order.size > cap) {
                    val oldest = order.pollFirst()!!
                    byId.remove(oldest.id)
                    floor = oldest
                    left++
                }
            }
            return RecordedIndex(ArrayList(order), left, lost)
        }
    }
}
