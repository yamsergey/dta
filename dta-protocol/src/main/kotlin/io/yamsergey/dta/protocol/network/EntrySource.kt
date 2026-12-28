package io.yamsergey.dta.protocol.network

/**
 * Feature 069: a history as an answer walks it, in first-record order. The app's history and the
 * tests give it as a list; this computer's archive reads it from disk as the walk goes, so no answer
 * needs a copy of the whole history.
 */
interface EntrySource : AutoCloseable {
    fun byId(id: String): NetworkEntry?

    /**
     * The entries in first-record order, reversed when [newestFirst]; links only when [links]; those
     * after the entry [after] (null: from the first). Null when [after] is not among them.
     */
    fun walk(newestFirst: Boolean, links: Boolean, after: String?): Sequence<NetworkEntry>?

    /** How many entries [walk] would give from the first, without walking them. */
    fun count(links: Boolean): Int

    /** The first entry in first-record order, without walking. */
    fun first(links: Boolean): String?

    /** A socket's messages in first-record order. */
    fun messagesOf(connectionId: String): List<WsMessageEntry>

    /**
     * [limit] of a socket's messages: the first ones, those around the message [around], or the last ones for "end". A source
     * over a large history reads only these.
     */
    fun messageWindow(connectionId: String, around: String?, limit: Int): MessageWindow {
        val all = messagesOf(connectionId)
        val start = MessageWindow.start(all.size, around, limit) { id -> all.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
        return MessageWindow(all.subList(start, start + minOf(limit, all.size - start)), start, all.size)
    }

    override fun close() {}
}

/** A socket's [messages] from the [start]th (from 0) of [total], in first-record order. */
class MessageWindow(val messages: List<WsMessageEntry>, val start: Int, val total: Int) {
    companion object {
        /** Where a window of [limit] of [total] starts; [position] is a message's place among them, null when it is none of them. */
        inline fun start(total: Int, around: String?, limit: Int, position: (String) -> Int?): Int {
            val take = minOf(limit, total)
            return when (around) {
                null -> 0
                "end" -> total - take
                else -> {
                    val at = position(around) ?: throw io.yamsergey.dta.protocol.rpc.InvalidParamsException("around names no message of this connection ('end' or the id of one of its messages)")
                    (at - take / 2).coerceIn(0, total - take)
                }
            }
        }
    }
}

/**
 * Opens the history for one answer (one consistent view of it). [filter] is the answer's resolved
 * filter: a source may leave out entries it certainly drops, never one it may keep; null: none.
 */
fun interface EntrySourceProvider {
    fun open(filter: NetworkFilter?): EntrySource

    /**
     * Feature 070: as [open], and [need] is what an entry's words must hold for the answer to keep
     * it ([WordNeeds]); a source with a word index may leave out the entries it knows lack it.
     */
    fun open(filter: NetworkFilter?, need: Need): EntrySource = open(filter)
}

/** A history held as a list (the app's, the tests'). */
class ListEntrySource(
    entriesOf: () -> List<NetworkEntry>,
    private val lookup: ((String) -> NetworkEntry?)? = null,
) : EntrySource {
    constructor(entries: List<NetworkEntry>, lookup: ((String) -> NetworkEntry?)? = null) : this({ entries }, lookup)

    /** D-037: the list is made only when an answer walks it; a lookup by id ([byId] with [lookup]) never does. */
    private val entries by lazy(entriesOf)
    private val withoutLinks by lazy { entries.filter { it !is LinkEntry } }
    private val byIds by lazy { entries.associateBy { it.id } }

    override fun byId(id: String): NetworkEntry? = if (lookup != null) lookup.invoke(id) else byIds[id]

    override fun walk(newestFirst: Boolean, links: Boolean, after: String?): Sequence<NetworkEntry>? {
        val chronological = if (links) entries else withoutLinks
        val all = if (newestFirst) chronological.asReversed() else chronological
        if (after == null) return all.asSequence()
        val at = all.indexOfFirst { it.id == after }
        return if (at < 0) null else all.subList(at + 1, all.size).asSequence()
    }

    override fun count(links: Boolean): Int = if (links) entries.size else withoutLinks.size

    override fun first(links: Boolean): String? = (if (links) entries else withoutLinks).firstOrNull()?.id

    override fun messagesOf(connectionId: String): List<WsMessageEntry> =
        entries.filter { it is WsMessageEntry && it.connectionId == connectionId }.map { it as WsMessageEntry }
}
