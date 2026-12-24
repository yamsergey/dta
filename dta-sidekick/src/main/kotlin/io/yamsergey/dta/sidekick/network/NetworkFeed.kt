package io.yamsergey.dta.sidekick.network

import io.yamsergey.dta.protocol.network.FeedBatch
import io.yamsergey.dta.protocol.network.FeedEnded
import io.yamsergey.dta.protocol.network.FeedOpenParams
import io.yamsergey.dta.protocol.network.FeedOpenResult
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Feature 068 (research R1, R4; the feed contract): the app's journal sent to this computer as one
 * feed. Opened from the position the computer read to, it sends what was written after it, then
 * each record once it is on disk, in [FeedBatch]es that each start where the previous ended.
 *
 * The writer thread only offers to a bounded queue and never waits (constitution I); one sender
 * thread per subscription sends. A subscriber that falls [maxQueued] records behind is ended at
 * the last position sent ([FeedEnded.OVERFLOW]) and opens again from there.
 */
class NetworkFeed(
    private val store: NetworkStore,
    /** Sends an event to one session (its id first). */
    private val send: (Long, String, JsonElement?) -> Unit,
    private val maxQueued: Int = 20_000,
) {
    private val ids = AtomicInteger()

    /** One subscription per session (feature 081, A3): a second session never ends the first one's. */
    private val subs = java.util.concurrent.ConcurrentHashMap<Long, Sub>()

    /** The subscription [session] holds, if any. */
    fun current(session: Long): String? = subs[session]?.id

    /** How many subscriptions are in force. */
    fun count(): Int = subs.size

    @Synchronized
    fun open(session: Long, params: FeedOpenParams): FeedOpenResult {
        val identity = store.identity()
        if (!identity.persisted) return FeedOpenResult(refused = FeedOpenResult.NOT_PERSISTED)
        if (store.isReading) return FeedOpenResult(refused = FeedOpenResult.READING)
        if (identity.journalId != params.journalId) return FeedOpenResult(refused = FeedOpenResult.JOURNAL_CHANGED)
        // D-137: the first is told (its thread sends `ended: replaced` once its queue is empty), not dropped in silence: its daemon
        // otherwise believes itself live, reads no pages and never sees what comes next.
        subs.remove(session)?.let { it.end(FeedEnded.REPLACED); it.release() }
        val sub = Sub(session, "f${ids.incrementAndGet()}", identity.journalId, params.after)
        val start = store.startLive(params.after, PAGE, onEnd = { sub.end(FeedEnded.CLOSED) }) { entry, at, takenMs -> sub.offer(entry, at, takenMs) }
            ?: return FeedOpenResult(refused = if (store.isReading) FeedOpenResult.READING else FeedOpenResult.BEHIND)
        sub.begin(start)
        subs[session] = sub
        return FeedOpenResult(subscription = sub.id)
    }

    /** [session] stops [subscription]; nothing more is sent for it. */
    @Synchronized
    fun close(session: Long, subscription: String) {
        val sub = subs[session]?.takeIf { it.id == subscription } ?: return
        sub.stop()
        sub.release()
        subs.remove(session)
    }

    /** [session] is gone: its subscription ends, the others go on. */
    @Synchronized
    fun sessionClosed(session: Long) {
        val sub = subs.remove(session) ?: return
        sub.stop()
        sub.release()
    }

    @Synchronized
    fun close() {
        for (sub in subs.values) { sub.stop(); sub.release() }
        subs.clear()
    }

    private inner class Sub(val session: Long, val id: String, val journalId: String, private var sentTo: String) {
        @Volatile
        private var live: NetworkStore.LiveHandle? = null

        private val queue = ArrayBlockingQueue<Triple<NetworkEntry, String, Long>>(maxQueued)

        @Volatile
        private var running = true

        @Volatile
        private var ended: String? = null
        private var first: NetworkStore.LiveStart? = null

        /** On the writer thread: never waits. */
        fun offer(entry: NetworkEntry, at: String, takenMs: Long) {
            if (!running || ended != null) return
            if (!queue.offer(Triple(entry, at, takenMs))) {
                ended = FeedEnded.OVERFLOW
                release()
            }
        }

        /** Unregisters from the store's writer. */
        fun release() {
            live?.let { store.stopLive(it) }
        }

        fun end(reason: String) {
            if (ended == null) ended = reason
        }

        fun stop() {
            running = false
        }

        fun begin(start: NetworkStore.LiveStart) {
            first = start
            live = start.handle
            thread(isDaemon = true, name = "dta-network-feed") { run() }
        }

        private fun run() {
            try {
                // What was written after the position, even none: it says where the live records start.
                first?.let { batch(it.records, it.to) }
                first = null
                val chunk = ArrayList<Triple<NetworkEntry, String, Long>>(BATCH)
                while (running) {
                    val next = queue.poll(50, TimeUnit.MILLISECONDS)
                    if (next == null) {
                        if (ended != null) break
                        continue
                    }
                    chunk += next
                    queue.drainTo(chunk, BATCH - 1)
                    batch(chunk.map { it.first }, chunk.last().second, waitedMs = store.now() - chunk.minOf { it.third })
                    chunk.clear()
                }
                val reason = ended
                if (running && reason != null) {
                    send(session, FeedEnded.EVENT, DtaJson.encodeToJsonElement(FeedEnded.serializer(), FeedEnded(id, reason, sentTo)))
                }
            } catch (_: InterruptedException) {
                // Stopped.
            } catch (_: Throwable) {
                // The session is gone: the daemon opens again when it is back.
            } finally {
                running = false
                release()
                subs.remove(session, this)
            }
        }

        private fun batch(records: List<NetworkEntry>, to: String, waitedMs: Long? = null) {
            if (!running) return
            send(session, FeedBatch.EVENT, DtaJson.encodeToJsonElement(FeedBatch.serializer(), FeedBatch(id, journalId, sentTo, to, records, smallBodies(store, records), waitedMs?.coerceAtLeast(0))))
            sentTo = to
        }
    }

    companion object {
        /** At most this many records follow the position a subscription opens from; more: read pages first. */
        const val PAGE = 2_000
        /** Records per live batch. */
        const val BATCH = 500
    }
}

/**
 * Feature 068 (research R3): the bodies of up to [FeedBody.MAX_BYTES] of [records], as they travel
 * with them: the latest record of an entry says which parts it holds; a body its preview holds
 * whole is not repeated, nor one larger than the limit (this computer fetches it by range).
 */
internal fun smallBodies(store: NetworkStore, records: List<NetworkEntry>): List<io.yamsergey.dta.protocol.network.FeedBody>? {
    val latest = LinkedHashMap<String, NetworkEntry>()
    for (r in records) latest[r.id] = r
    val out = ArrayList<io.yamsergey.dta.protocol.network.FeedBody>()
    for (entry in latest.values) {
        for (part in io.yamsergey.dta.protocol.network.BodyPart.entries) {
            val info = io.yamsergey.dta.protocol.network.NetworkHistoryView.bodyOf(entry, part) ?: continue
            if (info.storedBytes <= 0 || info.storedBytes > io.yamsergey.dta.protocol.network.FeedBody.MAX_BYTES || info.wholeText() != null) continue
            val bytes = runCatching { store.openBody(entry.id, part)?.use { it.readBytes() } }.getOrNull() ?: continue
            out += io.yamsergey.dta.protocol.network.FeedBody.of(entry.id, part, bytes, info.binary)
        }
    }
    return out.ifEmpty { null }
}
