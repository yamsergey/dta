package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.protocol.network.ArchiveDeleted
import io.yamsergey.dta.protocol.network.ArchiveListing
import io.yamsergey.dta.protocol.network.ArchiveScope
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.EntrySourceProvider
import io.yamsergey.dta.protocol.network.EpochCloseReason
import io.yamsergey.dta.protocol.network.NetworkEntry
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Feature 076 (research R4): the history as one store, over the [HostStore]s it is kept in. Writes go
 * to the epoch's own store (new epochs to the [active] one); an epoch lives in exactly one store and
 * is never split. Reads go to the store holding the epoch, or merge the readable stores in epoch order.
 * [moving] holds every write while a store is switched, so a move sees a still history.
 */
class CompositeStore(active: HostStore, readable: List<HostStore> = listOf(active)) : HistoryStore {
    private class State(val active: HostStore, val readable: List<HostStore>)

    @Volatile
    private var state = State(active, (listOf(active) + readable).distinct())
    private val gate = ReentrantReadWriteLock()
    private val owners = ConcurrentHashMap<String, HostStore>()

    val active: HostStore get() = state.active

    /** Every store this history reads, the active one first. */
    val readable: List<HostStore> get() = state.readable

    /** Runs [block] with every write held; reads go on. Not to be called from inside a write. */
    fun <T> moving(block: () -> T): T = gate.write(block)

    /** Makes [active] the store new history goes to, and [readable] the stores history is read from. Inside [moving]. */
    fun switchTo(active: HostStore, readable: List<HostStore> = listOf(active)) {
        owners.clear()
        state = State(active, (listOf(active) + readable).distinct())
    }

    private fun <T> write(block: () -> T): T = gate.read(block)

    private fun ownerOf(epochId: String): HostStore =
        owners[epochId] ?: (state.readable.firstOrNull { it.hasEpoch(epochId) } ?: state.active).also { owners[epochId] = it }

    private fun storesOf(epochIds: List<String>): Map<HostStore, List<String>> = epochIds.groupBy(::ownerOf)

    // --- state of this store as a whole

    override val hostId: String get() = state.active.hostId
    override val archivingStopped: String? get() = state.active.archivingStopped
    override val startedOver: String? get() = state.readable.firstNotNullOfOrNull { it.startedOver }

    // --- epochs and entries, by epoch

    override fun openEpoch(device: DeviceIdentity, packageName: String, installation: InstallationInfo, journalId: String, openedMs: Long): Epoch = write {
        state.active.openEpoch(device, packageName, installation, journalId, openedMs).also { owners[it.id] = state.active }
    }

    override fun liveEpoch(deviceKey: String, packageName: String): Epoch? =
        state.readable.firstNotNullOfOrNull { it.liveEpoch(deviceKey, packageName) }

    override fun closeEpoch(epochId: String, closedMs: Long, reason: EpochCloseReason, neverReceived: Int) = write { ownerOf(epochId).closeEpoch(epochId, closedMs, reason, neverReceived) }
    override fun putEntries(epochId: String, entries: List<NetworkEntry>): Set<String> = write { ownerOf(epochId).putEntries(epochId, entries) }
    override fun entries(epochId: String, afterSeq: Long, limit: Int): List<NetworkEntry> = ownerOf(epochId).entries(epochId, afterSeq, limit)
    override fun runs(epochId: String): List<RunCount> = ownerOf(epochId).runs(epochId)
    override fun networkCount(epochId: String): Int = ownerOf(epochId).networkCount(epochId)
    override fun entryCount(epochId: String): Int = ownerOf(epochId).entryCount(epochId)
    override fun putBody(epochId: String, entryId: String, part: BodyPart, input: InputStream): BodyRef = write { ownerOf(epochId).putBody(epochId, entryId, part, input) }
    override fun markNotArchived(epochId: String, entryId: String, part: BodyPart, reason: String) = write { ownerOf(epochId).markNotArchived(epochId, entryId, part, reason) }
    override fun bodyRef(epochId: String, entryId: String, part: BodyPart): BodyRef? = ownerOf(epochId).bodyRef(epochId, entryId, part)
    override fun openBody(sha256: String): InputStream? = state.readable.firstNotNullOfOrNull { it.openBody(sha256) }
    override fun partial(epochId: String, entryId: String, part: BodyPart): PartialBody = ownerOf(epochId).partial(epochId, entryId, part)
    override fun entry(epochId: String, entryId: String): NetworkEntry? = ownerOf(epochId).entry(epochId, entryId)

    override fun epochOf(epochIds: List<String>, entryId: String): String? =
        epochIds.asReversed().firstOrNull { ownerOf(it).entry(it, entryId) != null }

    override fun timeSpan(epochId: String): Pair<Long?, Long?> = ownerOf(epochId).timeSpan(epochId)
    override fun waitingCount(epochId: String): Int = ownerOf(epochId).waitingCount(epochId)
    override fun dropPending(epochId: String, entryId: String, part: BodyPart): Int = write { ownerOf(epochId).dropPending(epochId, entryId, part) }
    override fun setPending(epochId: String, entryId: String, parts: List<Pair<BodyPart, Long>>) = write { ownerOf(epochId).setPending(epochId, entryId, parts) }
    override fun isPending(epochId: String, entryId: String, part: BodyPart): Boolean = ownerOf(epochId).isPending(epochId, entryId, part)
    override fun pendingBodies(epochId: String): List<Triple<String, BodyPart, Long>> = ownerOf(epochId).pendingBodies(epochId)
    override fun countNotArchived(epochId: String): Int = ownerOf(epochId).countNotArchived(epochId)
    override fun installationOf(epochId: String): InstallationInfo? = ownerOf(epochId).installationOf(epochId)
    override fun versionOf(epochId: String): String? = ownerOf(epochId).versionOf(epochId)

    // --- by device and app

    override fun cursor(deviceKey: String, packageName: String): Cursor? = state.active.cursor(deviceKey, packageName)
    override fun setCursor(deviceKey: String, packageName: String, journalId: String, position: String?, lastId: String?) = write { state.active.setCursor(deviceKey, packageName, journalId, position, lastId) }

    override fun epochs(deviceKey: String, packageName: String, scope: ArchiveScope): List<Epoch> =
        state.readable.flatMap { it.epochs(deviceKey, packageName, scope) }.sortedBy { it.openedMs }

    override fun archivedCount(deviceKey: String, packageName: String): Int = state.readable.sumOf { it.archivedCount(deviceKey, packageName) }

    override fun findArchived(deviceKey: String, packageName: String, entryId: String): Pair<Epoch, NetworkEntry>? =
        state.readable.mapNotNull { it.findArchived(deviceKey, packageName, entryId) }.maxByOrNull { it.first.openedMs }

    override fun listing(): ArchiveListing = state.readable.map { it.listing() }.reduce { a, b -> ArchiveListing(a.devices + b.devices, a.bytes + b.bytes) }

    override fun delete(target: DeleteTarget, dryRun: Boolean): ArchiveDeleted {
        val stores = when (target) {
            is DeleteTarget.Epoch -> listOf(ownerOf(target.id))
            else -> state.readable
        }
        val parts = stores.map { it.delete(target, dryRun) }
        return ArchiveDeleted(parts.sumOf { it.epochs }, parts.sumOf { it.entries }, parts.sumOf { it.bodiesFreed }, parts.sumOf { it.bytesFreed })
    }

    // --- the word index: rowids belong to one store, so each store is asked for its own epochs

    override fun pendingWords(epochIds: List<String>, limit: Int): List<PendingWords> {
        val out = ArrayList<PendingWords>()
        for ((store, ids) in storesOf(epochIds)) {
            if (out.size >= limit) break
            out += store.pendingWords(ids, limit - out.size)
        }
        return out
    }

    override fun putWords(writes: List<WordWrite>) = write {
        writes.groupBy { w -> w.epochId?.let(::ownerOf) ?: state.active }.forEach { (store, ws) -> store.putWords(ws) }
    }

    override fun pendingWordCount(epochIds: List<String>): Int = storesOf(epochIds).entries.sumOf { (store, ids) -> store.pendingWordCount(ids) }
    override fun markDerivedPending(epochIds: List<String>) = write { storesOf(epochIds).forEach { (store, ids) -> store.markDerivedPending(ids) } }

    override fun wordFingerprint(deviceKey: String, packageName: String): String? = state.active.wordFingerprint(deviceKey, packageName)
    override fun setWordFingerprint(deviceKey: String, packageName: String, fingerprint: String) = write { state.readable.forEach { it.setWordFingerprint(deviceKey, packageName, fingerprint) } }
    override fun wordIndexBytes(): Long = state.readable.sumOf { it.wordIndexBytes().coerceAtLeast(0) }

    // --- reading answers

    override fun sources(epochIds: () -> List<String>, run: () -> RunBound?): EntrySourceProvider {
        // Resolved when an answer opens, so a store switched meanwhile is the one read.
        return CompositeSources(this, epochIds, run)
    }

    internal fun sourcesOf(epochs: List<String>, run: RunBound?, filter: io.yamsergey.dta.protocol.network.NetworkFilter?, need: io.yamsergey.dta.protocol.network.Need): io.yamsergey.dta.protocol.network.EntrySource {
        // Consecutive epochs of one store are read as one; epochs come in the order their entries come.
        val groups = mutableListOf<Pair<HostStore, MutableList<String>>>()
        epochs.forEach { id ->
            val owner = ownerOf(id)
            if (groups.lastOrNull()?.first === owner) groups.last().second += id else groups += owner to mutableListOf(id)
        }
        val parts = groups.map { (store, ids) -> store.readSource(ids, filter, need, run?.takeIf { it.epochId in ids }) }
        return if (parts.size == 1) parts.single() else CompositeEntrySource(parts)
    }

    override fun close() {
        state.readable.forEach { runCatching { it.close() } }
    }
}

private class CompositeSources(
    private val store: CompositeStore,
    private val epochs: () -> List<String>,
    private val run: () -> RunBound?,
) : EntrySourceProvider {
    override fun open(filter: io.yamsergey.dta.protocol.network.NetworkFilter?) = open(filter, io.yamsergey.dta.protocol.network.Need.Any)
    override fun open(filter: io.yamsergey.dta.protocol.network.NetworkFilter?, need: io.yamsergey.dta.protocol.network.Need) = store.sourcesOf(epochs(), run(), filter, need)
}

/**
 * Feature 076 (research R4): epochs read from two stores as one walk, in epoch order, oldest store
 * first. An entry read again in a later epoch of another store (a rollback across a switch) is not
 * folded: it shows once per epoch.
 */
internal class CompositeEntrySource(private val parts: List<io.yamsergey.dta.protocol.network.EntrySource>) : io.yamsergey.dta.protocol.network.EntrySource {
    override fun byId(id: String): NetworkEntry? = parts.asReversed().firstNotNullOfOrNull { it.byId(id) }

    override fun walk(newestFirst: Boolean, links: Boolean, after: String?): Sequence<NetworkEntry>? {
        val order = if (newestFirst) parts.asReversed() else parts
        var from = 0
        if (after != null) {
            from = order.indexOfFirst { it.byId(after) != null }
            if (from < 0) return null
        }
        return sequence {
            for (i in from until order.size) {
                val walk = order[i].walk(newestFirst, links, if (i == from) after else null) ?: continue
                yieldAll(walk)
            }
        }
    }

    override fun count(links: Boolean): Int = parts.sumOf { it.count(links) }
    override fun first(links: Boolean): String? = parts.firstNotNullOfOrNull { it.first(links) }
    override fun messagesOf(connectionId: String): List<io.yamsergey.dta.protocol.network.WsMessageEntry> = parts.flatMap { it.messagesOf(connectionId) }
    override fun close() = parts.forEach { runCatching { it.close() } }
}
