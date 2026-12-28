package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.ListEntrySource
import io.yamsergey.dta.protocol.network.EntrySource
import io.yamsergey.dta.protocol.network.EntryKind
import io.yamsergey.dta.protocol.network.NetworkFilter
import io.yamsergey.dta.protocol.network.Order
import io.yamsergey.dta.protocol.network.RunScope
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.BodyRangeResult
import io.yamsergey.dta.protocol.network.Coverage
import io.yamsergey.dta.protocol.network.FeedBatch
import io.yamsergey.dta.protocol.network.FeedEnded
import io.yamsergey.dta.protocol.network.FeedOpenParams
import io.yamsergey.dta.protocol.network.FeedOpenResult
import io.yamsergey.dta.protocol.network.HistoryContext
import io.yamsergey.dta.protocol.network.JournalIdentityResult
import io.yamsergey.dta.protocol.network.JournalPageResult
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.NetworkFilterEval
import io.yamsergey.dta.protocol.network.NetworkHistoryView
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import io.yamsergey.dta.protocol.rpc.CapabilityStatus
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.RpcReply
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList

/** A piece of a stored body: [bytes] from [offset] of [totalBytes]. */
class BodyChunk(val totalBytes: Long, val offset: Long, val bytes: ByteArray)

/** What a walk of a run could not give: [unread] entries, and [lostFiles] journal files that vanished while it read. */
class RunRead(val unread: Int = 0, val lostFiles: Int = 0)

/** What a feed says to whoever listens. */
interface FeedListener {
    fun onBatch(batch: FeedBatch)
    fun onEnded(ended: FeedEnded)
}

/**
 * The network answers the screens use (feature 081): the same ones whether the app runs (asked through the link)
 * or not (read from what it recorded). One interface so the models are tested with canned answers.
 */
interface NetworkApi {
    /** The answers come from the app's files: it is not running (or Android froze it). */
    val recorded: Boolean

    fun list(query: NetworkQuery): NetworkPage

    /** [query]'s rows among the entries of [ids] only: what a live search asks per batch, so the run is not walked again (D-432). */
    fun among(query: NetworkQuery, ids: List<String>): NetworkPage = list(query).let { page -> page.copy(entries = page.entries.filter { it.id in ids }) }

    /**
     * Every entry of the current run of [kinds], oldest first, each taken as it is reached and not kept: all of them,
     * whatever a list shows.
     */
    fun walkRun(kinds: List<EntryKind>, each: (NetworkEntry) -> Unit): RunRead {
        var cursor: String? = null
        do {
            val page = list(NetworkQuery(filter = NetworkFilter(kinds = kinds, runs = RunScope.CURRENT), limit = NetworkQuery.MAX_LIMIT, order = Order.OLDEST_FIRST, before = cursor))
            page.entries.forEach(each)
            cursor = page.next
        } while (cursor != null)
        return RunRead()
    }

    /**
     * One entry. A connection lists up to [limit] of its messages (all it keeps, up to 1000, without): with [around] a window — the message of
     * that id in the middle, or "end" for the last ones. An older app ignores both and lists its first 1000.
     */
    fun entry(id: String, around: String? = null, limit: Int? = null): NetworkEntryDetail

    /** [length] bytes of a stored body from [offset]; fewer at its end. */
    fun bodyRange(id: String, part: BodyPart, offset: Long, length: Long): BodyChunk

    /** Follows what the app records from now on; null when it cannot (the app is not running). Close it to stop. */
    fun openFeed(listener: FeedListener): AutoCloseable?
}

/**
 * The running app's answers ([live]) while [running], else what it recorded ([files]). A read that finds the app frozen
 * or gone on the way is answered from the files too: the person asked for the record, not for the app.
 */
class SwitchingNetworkApi(private val running: () -> Boolean, private val live: NetworkApi, private val files: NetworkApi) : NetworkApi {
    private val current: NetworkApi get() = if (running()) live else files
    override val recorded: Boolean get() = current.recorded
    override fun list(query: NetworkQuery): NetworkPage = read { it.list(query) }
    override fun among(query: NetworkQuery, ids: List<String>): NetworkPage = read { it.among(query, ids) }
    override fun entry(id: String, around: String?, limit: Int?): NetworkEntryDetail = read { it.entry(id, around, limit) }
    override fun bodyRange(id: String, part: BodyPart, offset: Long, length: Long): BodyChunk = read { it.bodyRange(id, part, offset, length) }
    override fun openFeed(listener: FeedListener): AutoCloseable? = current.openFeed(listener)

    /** A walk the app leaves half way is finished from the files, without what was given already. */
    override fun walkRun(kinds: List<EntryKind>, each: (NetworkEntry) -> Unit): RunRead {
        val asked = current
        if (asked === files) return files.walkRun(kinds, each)
        val given = HashSet<String>()
        return try {
            live.walkRun(kinds) { given += it.id; each(it) }
        } catch (e: NotRunningException) {
            files.walkRun(kinds) { if (it.id !in given) each(it) }
        }
    }

    private fun <T> read(ask: (NetworkApi) -> T): T {
        val asked = current
        return try {
            ask(asked)
        } catch (e: NotRunningException) {
            if (asked === files) throw e
            ask(files)
        }
    }
}

/** Events the sidekick sent, handed on to whoever asked. */
class EventHub {
    private val listeners = CopyOnWriteArrayList<(Event) -> Unit>()

    fun add(listener: (Event) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    fun dispatch(event: Event) {
        listeners.forEach { runCatching { it(event) } }
    }
}

/** The running app, asked through the link: `network_list`, `network_entry`, `network_body_range`, the feed. */
class LinkNetworkApi(
    private val call: (method: String, params: JsonObject?, timeoutMs: Long) -> RpcReply,
    private val events: EventHub,
) : NetworkApi {
    override val recorded: Boolean get() = false

    override fun list(query: NetworkQuery): NetworkPage =
        DtaJson.decodeFromJsonElement(NetworkPage.serializer(), call("network_list", query.toJson(), CALL_MS).result)

    override fun among(query: NetworkQuery, ids: List<String>): NetworkPage =
        DtaJson.decodeFromJsonElement(NetworkPage.serializer(), call("network_list", JsonObject(query.toJson() + ("ids" to JsonArray(ids.map(::JsonPrimitive)))), CALL_MS).result)

    override fun entry(id: String, around: String?, limit: Int?): NetworkEntryDetail =
        DtaJson.decodeFromJsonElement(NetworkEntryDetail.serializer(), call("network_entry", buildJsonObject {
            put("id", id); around?.let { put("around", it) }; limit?.let { put("limit", it) }
        }, CALL_MS).result)

    override fun bodyRange(id: String, part: BodyPart, offset: Long, length: Long): BodyChunk {
        val reply = call("network_body_range", buildJsonObject {
            put("id", id); put("part", wire(part)); put("offset", offset); put("length", length)
        }, BODY_MS)
        val range = DtaJson.decodeFromJsonElement(BodyRangeResult.serializer(), reply.result)
        val out = java.io.ByteArrayOutputStream()
        reply.binaries.forEach { out.write(it) }
        return BodyChunk(range.totalBytes, range.offset, out.toByteArray())
    }

    /**
     * Opens the app's feed from now on (`network_identity`, then `network_feed_open` past the end of the journal): the
     * records the app writes from here on. The caller reads the list again once this returns, which covers what was
     * written between its own read and the feed opening.
     */
    override fun openFeed(listener: FeedListener): AutoCloseable? {
        val lock = Any()
        var subscription: String? = null
        val early = ArrayList<FeedBatch>()
        val registration = events.add { event ->
            when (event.name) {
                FeedBatch.EVENT -> event.data?.let { runCatching { DtaJson.decodeFromJsonElement(FeedBatch.serializer(), it) }.getOrNull() }?.let { batch ->
                    synchronized(lock) {
                        val sub = subscription
                        if (sub == null) early += batch else if (batch.subscription == sub) listener.onBatch(batch)
                    }
                }
                FeedEnded.EVENT -> event.data?.let { runCatching { DtaJson.decodeFromJsonElement(FeedEnded.serializer(), it) }.getOrNull() }
                    ?.takeIf { it.subscription == subscription }?.let(listener::onEnded)
            }
        }
        try {
            val identity = DtaJson.decodeFromJsonElement(JournalIdentityResult.serializer(), call("network_identity", null, CALL_MS).result)
            if (!identity.persisted) { registration.close(); return null }
            // From now on: a position past the end of the journal. Reading the app's whole history to find its end kept it busy
            // for seconds; what was written before this call is read by the list (and again by the caller once the feed is open).
            val opened = DtaJson.decodeFromJsonElement(FeedOpenResult.serializer(),
                call("network_feed_open", DtaJson.encodeToJsonElement(FeedOpenParams.serializer(), FeedOpenParams(identity.journalId, FROM_NOW)) as JsonObject, CALL_MS).result)
            val id = opened.subscription
            if (id != null) {
                synchronized(lock) {
                    subscription = id
                    early.filter { it.subscription == id }.forEach(listener::onBatch)
                    early.clear()
                }
                return AutoCloseable {
                    registration.close()
                    runCatching { call("network_feed_close", buildJsonObject { put("subscription", id) }, 5_000) }
                }
            }
        } catch (e: Exception) {
            registration.close()
            throw e
        }
        registration.close()
        return null
    }

    companion object {
        /** A live app answers a list in milliseconds; none in this time means Android froze it. */
        private const val CALL_MS = 15_000L
        private const val BODY_MS = 20_000L
        /** A journal position past any segment: the feed starts with the next record written. */
        const val FROM_NOW = "${Int.MAX_VALUE}:0"

        fun wire(part: BodyPart): String = (DtaJson.encodeToJsonElement(BodyPart.serializer(), part) as JsonPrimitive).content
    }
}

/**
 * What the app recorded, answered like the app answers (feature 081, FR-004): the same [NetworkHistoryView] the
 * sidekick uses runs over the entries of the files, so a recorded list reads like a live one. Bodies come from the
 * body files; nothing is written and the app is not woken.
 */
class RecordedNetworkApi(private val run: () -> RecordedRun?) : NetworkApi {
    companion object {
        /** Ends the statement of the older entries this view leaves unread. */
        const val NOT_READ = "older entries not read here"
    }

    override val recorded: Boolean get() = true

    /** The recorded files as the history view walks them: an entry is decoded when the answer reaches it (D-409). */
    private class Files(private val recorded: RecordedRun?) : EntrySource {
        private val connections = HashMap<String, NetworkEntry?>()

        override fun byId(id: String): NetworkEntry? = connections[id] ?: recorded?.entry(id).also { if (it is WsConnectionEntry) connections[id] = it }

        override fun walk(newestFirst: Boolean, links: Boolean, after: String?): Sequence<NetworkEntry>? =
            if (recorded == null) emptySequence<NetworkEntry>().takeIf { after == null } else recorded.walk(newestFirst, links, after)

        override fun count(links: Boolean): Int = recorded?.count(links) ?: 0

        override fun first(links: Boolean): String? = recorded?.first(links)

        override fun messagesOf(connectionId: String): List<WsMessageEntry> =
            recorded?.messageIds(connectionId).orEmpty().mapNotNull { recorded?.entry(it) as? WsMessageEntry }
    }

    private fun view(recorded: RecordedRun?, source: () -> EntrySource = { Files(recorded) }): NetworkHistoryView = NetworkHistoryView.over(
        sources = { source() },
        context = {
            HistoryContext(
                runId = recorded?.currentRun().orEmpty(),
                coverage = Coverage(searched = recorded?.count(true) ?: 0, stored = recorded?.stored ?: 0, earliestMs = recorded?.earliestMs(), persisted = true,
                    evicted = recorded?.evicted ?: 0, archivedOnly = recorded?.archivedOnly?.takeIf { it.isNotEmpty() }),
                capture = CapabilityStatus("network", CapabilityStatus.Status.AVAILABLE),
            )
        },
        bodyBytes = { entry, part -> recorded?.bodyFile(entry.id, part)?.let { NetworkFilterEval.BodyBytes(it.readBytes(), false) } },
    )

    override fun list(query: NetworkQuery): NetworkPage {
        val recorded = run()
        val page = view(recorded).list(query)
        // Constitution X: what the view does not read is said with the page.
        val left = recorded?.notRead?.takeIf { it > 0 } ?: return page
        return page.copy(coverage = page.coverage.copy(notSearched = listOf("$left $NOT_READ") + page.coverage.notSearched.orEmpty()))
    }

    /** From the files themselves: the list here reads the newest entries only. */
    override fun walkRun(kinds: List<EntryKind>, each: (NetworkEntry) -> Unit): RunRead = run()?.walkRun(kinds.toSet(), each) ?: RunRead()

    /** A socket is answered over its window alone: a busy one has far more messages than a window shows. */
    override fun entry(id: String, around: String?, limit: Int?): NetworkEntryDetail {
        val recorded = run()
        val most = limit ?: NetworkEntryDetail.MAX_MESSAGES
        val socket = recorded?.entry(id) as? WsConnectionEntry ?: return view(recorded).entry(id, around, most)
        if (most < 1) throw InvalidParamsException("limit is 1 or more (messages to list)")
        val all = recorded.messageIds(id)
        val take = minOf(most, NetworkEntryDetail.MAX_MESSAGES, all.size)
        val start = when (around) {
            null -> 0
            "end" -> all.size - take
            else -> {
                val at = all.indexOf(around)
                if (at < 0) throw InvalidParamsException("around names no message of $id ('end' or the id of one of its messages)")
                (at - take / 2).coerceIn(0, all.size - take)
            }
        }
        val window = all.subList(start, start + take).mapNotNull { recorded.entry(it) }
        val detail = view(recorded) { ListEntrySource(listOf<NetworkEntry>(socket) + window) }.entry(id, null, most)
        return detail.copy(messagesBefore = start.takeIf { it > 0 }, messagesTruncated = (all.size - start - take).takeIf { it > 0 })
    }

    override fun bodyRange(id: String, part: BodyPart, offset: Long, length: Long): BodyChunk {
        val recorded = run()
        val file = recorded?.bodyFile(id, part)
        if (file != null) {
            RandomAccessFile(file, "r").use { f ->
                val total = f.length()
                val n = (minOf(total, offset + length) - offset).coerceAtLeast(0).toInt()
                val bytes = ByteArray(n)
                f.seek(offset)
                f.readFully(bytes)
                return BodyChunk(total, offset, bytes)
            }
        }
        // A small body the entry's own preview holds whole.
        val entry = recorded?.entry(id)
        val text = entry?.let { NetworkHistoryView.bodyOf(it, part)?.wholeText() }?.toByteArray(Charsets.UTF_8)
            ?: throw IllegalStateException("the body of $id is not stored on this device (evicted or never kept)")
        val n = (minOf(text.size.toLong(), offset + length) - offset).coerceAtLeast(0).toInt()
        return BodyChunk(text.size.toLong(), offset, text.copyOfRange(offset.toInt(), offset.toInt() + n))
    }

    override fun openFeed(listener: FeedListener): AutoCloseable? = null
}
