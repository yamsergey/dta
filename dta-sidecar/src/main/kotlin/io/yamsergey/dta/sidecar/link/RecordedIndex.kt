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

    @Serializable
    private class Record(val entry: Head)

    @Serializable
    private class Head(val id: String, val type: String = "", val connectionId: String? = null)

    val position: Map<String, Int> = HashMap<String, Int>(slots.size * 2).also { map -> slots.forEachIndexed { i, s -> map[s.id] = i } }

    val links: Int = slots.count { it.link }

    /** A socket's message ids, oldest first. */
    val messages: Map<String, List<String>> = HashMap<String, MutableList<String>>().also { map ->
        slots.forEach { s -> s.connectionId?.let { map.getOrPut(it) { ArrayList() } += s.id } }
    }

    companion object {
        val EMPTY = RecordedIndex(emptyList(), 0, emptyList())

        private var last: Pair<String, RecordedIndex>? = null

        /** The start time in an id `r<startMs>-<pid>:<n>`; 0 for an id of another shape. */
        fun runStart(id: String): Long = id.substringBeforeLast(':').removePrefix("r").substringBefore('-').toLongOrNull() ?: 0L

        @Synchronized
        fun of(root: File?, reader: JournalReader, cap: Int): RecordedIndex {
            val state = root?.let { File(it, "state.json") }
            val stamp = "$cap;${state?.lastModified()}:${state?.length()};" + reader.segmentFiles().joinToString(";") { "${it.path}:${it.length()}:${it.lastModified()}" }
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
                val head = runCatching { DtaJson.decodeFromString(Record.serializer(), text).entry }.getOrNull() ?: return@scan
                if (reader.gone(head.id)) return@scan
                val slot = Slot(head.id, runStart(head.id), head.id.substringAfterLast(':').toLongOrNull() ?: 0L, segment, offset, length, head.type == "link", head.connectionId)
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
