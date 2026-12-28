package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.Coverage
import io.yamsergey.dta.protocol.network.FeedBatch
import io.yamsergey.dta.protocol.network.FeedEnded
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.sidecar.link.BodyChunk
import io.yamsergey.dta.sidecar.link.FeedListener
import io.yamsergey.dta.sidecar.link.NetworkApi

/** Canned answers for the network models: what the sidekick would say, no socket. */
class FakeNetworkApi(
    var entries: List<NetworkEntry> = emptyList(),
    override var recorded: Boolean = false,
    var stored: Int? = null,
) : NetworkApi {
    var evicted = 0
    /** As a running app: its answers say how many entries its current run has. */
    var countsRun = false
    private fun runEntries() = if (countsRun) entries.size else null
    /** What a query line keeps; every entry without one. */
    var keeps: (NetworkEntry) -> Boolean = { true }
    var archivedOnly: Map<String, Int>? = null
    val queries = mutableListOf<NetworkQuery>()
    val details = mutableMapOf<String, NetworkEntryDetail>()
    val bodies = mutableMapOf<Pair<String, BodyPart>, ByteArray>()
    val ranges = mutableListOf<Triple<String, Long, Long>>()
    var failure: Exception? = null
    var onList: () -> Unit = {}

    /** The last line a list was asked with: the top bar's own count read, which follows a filtered list, has none. */
    fun lastLine(): String? = queries.lastOrNull { it.q != null }?.q
    var listener: FeedListener? = null
    var feedOpened = 0
    /** The app cannot be followed now: it is still reading its history. */
    var refuseFeed = false

    override fun list(query: NetworkQuery): NetworkPage {
        onList()
        queries += query
        failure?.let { throw it }
        val kept = if (query.q == null) entries else entries.filter(keeps)
        val kinds = query.filter?.kinds
        val matching = if (query.order == io.yamsergey.dta.protocol.network.Order.OLDEST_FIRST) kept.filter { e -> kinds == null || kindOf(e) in kinds }.sortedBy { it.timeMs } else kept
        val start = if (query.before == null) 0 else matching.indexOfFirst { it.id == query.before } + 1
        val page = matching.drop(start).take(query.limit)
        val more = start + page.size < matching.size
        return NetworkPage(page.map { it.summary() }, next = if (more) page.last().id else null,
            coverage = Coverage(searched = entries.size, stored = stored ?: entries.size, persisted = true, evicted = evicted, archivedOnly = archivedOnly, runEntries = runEntries()))
    }

    /** The ids each [among] was asked for. */
    val amongCalls = mutableListOf<List<String>>()

    override fun among(query: NetworkQuery, ids: List<String>): NetworkPage {
        failure?.let { throw it }
        amongCalls += ids
        val kept = entries.filter { it.id in ids }.let { asked -> if (query.q == null) asked else asked.filter(keeps) }
        return NetworkPage(kept.map { it.summary() }, coverage = Coverage(searched = ids.size, stored = stored ?: entries.size, persisted = true, runEntries = runEntries()))
    }

    private fun kindOf(e: NetworkEntry) = when (e) {
        is io.yamsergey.dta.protocol.network.WsConnectionEntry -> io.yamsergey.dta.protocol.network.EntryKind.WS_CONNECTION
        is io.yamsergey.dta.protocol.network.WsMessageEntry -> io.yamsergey.dta.protocol.network.EntryKind.WS_MESSAGE
        is io.yamsergey.dta.protocol.network.HttpEntry -> io.yamsergey.dta.protocol.network.EntryKind.HTTP
        else -> null
    }

    /** What each entry read asked for: id, around, limit. */
    val entryCalls = mutableListOf<Triple<String, String?, Int?>>()

    override fun entry(id: String, around: String?, limit: Int?): NetworkEntryDetail {
        failure?.let { throw it }
        entryCalls += Triple(id, around, limit)
        return details[id] ?: NetworkEntryDetail(entries.first { it.id == id })
    }

    override fun bodyRange(id: String, part: BodyPart, offset: Long, length: Long): BodyChunk {
        failure?.let { throw it }
        ranges += Triple(id, offset, length)
        val all = bodies[id to part] ?: throw IllegalStateException("no body")
        val from = offset.toInt().coerceAtMost(all.size)
        val to = (offset + length).toInt().coerceAtMost(all.size)
        return BodyChunk(all.size.toLong(), offset, all.copyOfRange(from, to))
    }

    override fun openFeed(listener: FeedListener): AutoCloseable? {
        if (recorded || refuseFeed) return null
        feedOpened++
        this.listener = listener
        return AutoCloseable { if (this.listener === listener) this.listener = null }
    }

    fun emit(vararg records: NetworkEntry) {
        listener!!.onBatch(FeedBatch("f1", "j1", "0:0", "0:${records.size}", records.toList()))
    }

    fun end(reason: String) = listener!!.onEnded(FeedEnded("f1", reason, "0:0"))

    companion object {
        fun http(
            n: Int, status: Int? = 200, url: String = "http://127.0.0.1:8090/weather/places?q=$n", method: String = "GET",
            durationMs: Long? = 22, timeMs: Long = 1_700_000_000_000L + n * 1000L, library: String = "okhttp3",
            interventions: List<io.yamsergey.dta.protocol.network.InterventionRecord> = emptyList(), responseBytes: Long? = 104,
            responseType: String? = "application/json",
        ) = HttpEntry(
            id = "r1:$n", runId = "r1", timeMs = timeMs, library = library, method = method, url = url,
            state = if (status == null) HttpState.PENDING else HttpState.COMPLETE, status = status, durationMs = durationMs,
            responseBody = responseBytes?.let { BodyInfo(BodyPart.RESPONSE, it, contentType = responseType, completeness = Completeness.COMPLETE) },
            interventions = interventions,
        )
    }
}
