package io.yamsergey.dta.sidecar.link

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
import io.yamsergey.dta.protocol.rpc.CapabilityStatus
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.RpcReply
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList

/** A piece of a stored body: [bytes] from [offset] of [totalBytes]. */
class BodyChunk(val totalBytes: Long, val offset: Long, val bytes: ByteArray)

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

    fun entry(id: String): NetworkEntryDetail

    /** [length] bytes of a stored body from [offset]; fewer at its end. */
    fun bodyRange(id: String, part: BodyPart, offset: Long, length: Long): BodyChunk

    /** Follows what the app records from now on; null when it cannot (the app is not running). Close it to stop. */
    fun openFeed(listener: FeedListener): AutoCloseable?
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

    override fun entry(id: String): NetworkEntryDetail =
        DtaJson.decodeFromJsonElement(NetworkEntryDetail.serializer(), call("network_entry", buildJsonObject { put("id", id) }, CALL_MS).result)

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
     * Opens the app's feed from the end of its journal: the journal is read to its end first (the feed starts after a
     * position), then `network_feed_open` from there; records written in between come in the feed's first batch.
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
            repeat(MAX_ANCHORS) {
                val identity = DtaJson.decodeFromJsonElement(JournalIdentityResult.serializer(), call("network_identity", null, CALL_MS).result)
                if (!identity.persisted) { registration.close(); return null }
                var after = "0:0"
                while (true) {
                    val page = DtaJson.decodeFromJsonElement(JournalPageResult.serializer(), call("network_journal", buildJsonObject {
                        put("after", after); put("limit", ANCHOR_PAGE)
                    }, BODY_MS).result)
                    after = page.next
                    if (page.end) break
                }
                val opened = DtaJson.decodeFromJsonElement(FeedOpenResult.serializer(),
                    call("network_feed_open", DtaJson.encodeToJsonElement(FeedOpenParams.serializer(), FeedOpenParams(identity.journalId, after)) as JsonObject, CALL_MS).result)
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
                // Behind or a new journal: read again; still reading its earlier runs, or no journal: no feed for now.
                if (opened.refused == FeedOpenResult.READING || opened.refused == FeedOpenResult.NOT_PERSISTED) { registration.close(); return null }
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
        private const val CALL_MS = 8_000L
        private const val BODY_MS = 20_000L
        private const val MAX_ANCHORS = 3
        private const val ANCHOR_PAGE = 5_000

        fun wire(part: BodyPart): String = (DtaJson.encodeToJsonElement(BodyPart.serializer(), part) as JsonPrimitive).content
    }
}

/**
 * What the app recorded, answered like the app answers (feature 081, FR-004): the same [NetworkHistoryView] the
 * sidekick uses runs over the entries of the files, so a recorded list reads like a live one. Bodies come from the
 * body files; nothing is written and the app is not woken.
 */
class RecordedNetworkApi(private val run: () -> RecordedRun?) : NetworkApi {
    override val recorded: Boolean get() = true

    private fun view(recorded: RecordedRun?): NetworkHistoryView {
        val entries = recorded?.all()?.first.orEmpty()
        val byId = entries.associateBy { it.id }
        return NetworkHistoryView(
            entries = { entries },
            byId = { byId[it] },
            context = {
                HistoryContext(
                    runId = entries.lastOrNull()?.runId.orEmpty(),
                    coverage = Coverage(searched = entries.size, stored = entries.size, earliestMs = entries.firstOrNull()?.timeMs, persisted = true),
                    capture = CapabilityStatus("network", CapabilityStatus.Status.AVAILABLE),
                )
            },
            bodyBytes = { entry, part -> recorded?.bodyFile(entry.id, part)?.let { NetworkFilterEval.BodyBytes(it.readBytes(), false) } },
        )
    }

    override fun list(query: NetworkQuery): NetworkPage = view(run()).list(query)

    override fun entry(id: String): NetworkEntryDetail = view(run()).entry(id)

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
        val entry = recorded?.all()?.first?.firstOrNull { it.id == id }
        val text = entry?.let { NetworkHistoryView.bodyOf(it, part)?.wholeText() }?.toByteArray(Charsets.UTF_8)
            ?: throw IllegalStateException("the body of $id is not stored on this device (evicted or never kept)")
        val n = (minOf(text.size.toLong(), offset + length) - offset).coerceAtLeast(0).toInt()
        return BodyChunk(text.size.toLong(), offset, text.copyOfRange(offset.toInt(), offset.toInt() + n))
    }

    override fun openFeed(listener: FeedListener): AutoCloseable? = null
}
