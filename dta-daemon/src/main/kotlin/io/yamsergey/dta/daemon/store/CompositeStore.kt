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
    /** An epoch closed by turning "Keep on disk" off, and the one that continues it (research R4). */
    private val successors = ConcurrentHashMap<String, Epoch>()

    val active: HostStore get() = state.active

    /** Every store this history reads, the active one first. */
    val readable: List<HostStore> get() = state.readable

    /** Runs [block] with every write held; reads go on. Not to be called from inside a write. */
    fun <T> moving(block: () -> T): T = gate.write(block)

    /** Makes [active] the store new history goes to, and [readable] the stores history is read from. Inside [moving]. */
    fun switchTo(active: HostStore, readable: List<HostStore> = listOf(active), successors: Map<String, Epoch> = emptyMap()) {
        this.successors += successors
        owners.clear()
        state = State(active, (listOf(active) + readable).distinct())
    }

    private fun <T> write(block: () -> T): T = gate.read(block)

    /** The epoch a write meant for [epochId] belongs to now: where "Keep on disk" turned off moved its journal. */
    private fun resolve(epochId: String): String {
        var id = epochId
        while (true) id = successors[id]?.id ?: return id
    }

    override fun successorOf(epochId: String): Epoch? = resolve(epochId).takeIf { it != epochId }?.let { id -> successors.values.firstOrNull { it.id == id } }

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

    override fun closeEpoch(epochId: String, closedMs: Long, reason: EpochCloseReason, neverReceived: Int) = write { resolve(epochId).let { id -> ownerOf(id).closeEpoch(id, closedMs, reason, neverReceived) } }
    override fun putEntries(epochId: String, entries: List<NetworkEntry>): Set<String> = write { resolve(epochId).let { id -> ownerOf(id).putEntries(id, entries) } }
    override fun entries(epochId: String, afterSeq: Long, limit: Int): List<NetworkEntry> = ownerOf(epochId).entries(epochId, afterSeq, limit)
    override fun runs(epochId: String): List<RunCount> = ownerOf(epochId).runs(epochId)
    override fun runLastMs(epochId: String, runId: String): Long? = ownerOf(epochId).runLastMs(epochId, runId)
    // D-269: an epoch whose entries the successor carried is not counted twice (the successor holds them).
    override fun networkCount(epochId: String): Int = if (successors.containsKey(epochId)) 0 else ownerOf(epochId).networkCount(epochId)
    override fun entryCount(epochId: String): Int = ownerOf(epochId).entryCount(epochId)
    override fun putBody(epochId: String, entryId: String, part: BodyPart, input: InputStream): BodyRef = write { resolve(epochId).let { id -> ownerOf(id).putBody(id, entryId, part, input) } }
    override fun markNotArchived(epochId: String, entryId: String, part: BodyPart, reason: String) = write { resolve(epochId).let { id -> ownerOf(id).markNotArchived(id, entryId, part, reason) } }
    override fun bodyRef(epochId: String, entryId: String, part: BodyPart): BodyRef? = ownerOf(epochId).bodyRef(epochId, entryId, part)
    override fun openBody(sha256: String): InputStream? = state.readable.firstNotNullOfOrNull { it.openBody(sha256) }

    /**
     * D-315: a partial body belongs to the store its epoch is in when the copy starts. Once a switch moved the epoch to another store, nothing more is
     * written to the one left behind (its folder is deleted, or it is history on disk the user turned off): [PartialMovedException], and the copy
     * starts again in the new store.
     */
    override fun partial(epochId: String, entryId: String, part: BodyPart): PartialBody = write {
        val id = resolve(epochId)
        val store = ownerOf(id)
        val held = store.partial(id, entryId, part)
        object : PartialBody {
            private fun <T> here(block: () -> T): T = write {
                if (ownerOf(resolve(epochId)) !== store) throw PartialMovedException()
                block()
            }
            override val size: Long get() = here { held.size }
            override fun append(bytes: ByteArray) = here { held.append(bytes) }
            override fun input(): InputStream = here { held.input() }
            override fun delete() = held.delete()
        }
    }

    override fun entry(epochId: String, entryId: String): NetworkEntry? = ownerOf(epochId).entry(epochId, entryId)

    override fun epochOf(epochIds: List<String>, entryId: String): String? =
        epochIds.asReversed().firstOrNull { ownerOf(it).entry(it, entryId) != null }

    override fun timeSpan(epochId: String): Pair<Long?, Long?> = ownerOf(epochId).timeSpan(epochId)
    override fun waitingCount(epochId: String): Int = ownerOf(epochId).waitingCount(epochId)
    override fun dropPending(epochId: String, entryId: String, part: BodyPart): Int = write { resolve(epochId).let { id -> ownerOf(id).dropPending(id, entryId, part) } }
    override fun setPending(epochId: String, entryId: String, parts: List<Pair<BodyPart, Long>>) = write { resolve(epochId).let { id -> ownerOf(id).setPending(id, entryId, parts) } }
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

    /** Installation ids are each store's own; the session's are shifted so the two never meet (a delete by id finds its store). */
    private fun offset(store: HostStore) = if (store.medium is SessionMedium) SESSION_IDS else 0L

    override fun entriesHeldOnce(deviceKey: String, packageName: String): Map<String, Long> = heldOnce(state.readable, deviceKey, packageName)

    override fun bodyBytesHeldOnce(deviceKey: String, packageName: String): Long = bodyBytesHeldOnce(state.readable, deviceKey, packageName)

    override fun listing(): ArchiveListing {
        val lists = state.readable.map { s -> s to s.listing() }
        if (lists.size == 1) return lists.single().second
        val devices = lists.flatMap { (s, l) -> l.devices.map { d -> d.copy(apps = d.apps.map { a -> a.copy(installations = a.installations.map { i -> i.copy(id = i.id + offset(s)) }) }) } }
        val merged = devices.groupBy { it.key }.map { (_, ds) ->
            ds.first().copy(apps = ds.flatMap { it.apps }.groupBy { it.packageName }.map { (pkg, apps) -> io.yamsergey.dta.protocol.network.ArchiveApp(pkg, apps.flatMap { it.installations }) })
        }
        return ArchiveListing(merged, lists.sumOf { it.second.bytes })
    }

    override fun delete(target: DeleteTarget, dryRun: Boolean): ArchiveDeleted {
        val stores = when (target) {
            is DeleteTarget.Epoch -> listOf(ownerOf(target.id))
            is DeleteTarget.ClosedBefore -> if (target.diskOnly) state.readable.filter { it.medium is DiskMedium } else state.readable
            is DeleteTarget.Installation -> listOf(state.readable.firstOrNull { offset(it) == target.id / SESSION_IDS * SESSION_IDS } ?: state.active)
            else -> state.readable
        }
        val local = if (target is DeleteTarget.Installation) DeleteTarget.Installation(target.id % SESSION_IDS) else target
        val parts = stores.map { it.delete(local, dryRun) }
        // D-269 (011 FR-018): the epochs still open on disk (Keep on disk is on) are the live history; a delete never takes them, and says how many it left.
        val pkg = when (target) { is DeleteTarget.ClosedBefore -> target.packageName; is DeleteTarget.App -> target.packageName; is DeleteTarget.Package -> target.packageName; else -> null }
        val keptLive = if (target is DeleteTarget.Epoch) 0 else stores.filter { it.medium is DiskMedium }.sumOf { it.openEpochCount(pkg) }
        return ArchiveDeleted(parts.sumOf { it.epochs }, parts.sumOf { it.entries }, parts.sumOf { it.bodiesFreed }, parts.sumOf { it.bytesFreed }, keptLive)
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
        // D-269: an epoch closed by turning Keep on disk off, whose run goes on in a successor that carried all its entries, is read through the successor only.
        val covered = epochs.filter { e -> successors[e]?.id?.let { it in epochs } == true }.toSet()
        // Consecutive epochs of one store are read as one; epochs come in the order their entries come.
        val groups = mutableListOf<Pair<HostStore, MutableList<String>>>()
        epochs.filter { it !in covered }.forEach { id ->
            val owner = ownerOf(id)
            if (groups.lastOrNull()?.first === owner) groups.last().second += id else groups += owner to mutableListOf(id)
        }
        val parts = groups.map { (store, ids) -> store.readSource(ids, filter, need, run?.takeIf { it.epochId in ids }) }
        return if (parts.size == 1) parts.single() else CompositeEntrySource(parts)
    }

    override fun close() {
        state.readable.forEach { runCatching { it.close() } }
    }

    private companion object {
        const val SESSION_IDS = 1_000_000_000L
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
 * first. An entry read again in a later epoch of another store (a rollback across a switch, a body
 * still to copy carried over) is given once, in its latest state, as inside one store (071). [count]
 * adds the parts, as a store's own count adds its epochs.
 */
internal class CompositeEntrySource(private val parts: List<StoreEntrySource>) : io.yamsergey.dta.protocol.network.EntrySource {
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
                // An entry a newer part holds too (read again after a switch or a rollback) is given once, as that part gives it.
                val newer = if (newestFirst) order.subList(0, i) else order.subList(i + 1, order.size)
                if (newer.isEmpty()) yieldAll(walk)
                else for (chunk in walk.chunked(200)) {
                    val shadowed = newer.flatMapTo(HashSet()) { it.present(chunk.map { e -> e.id }) }
                    yieldAll(chunk.filter { it.id !in shadowed })
                }
            }
        }
    }

    override fun count(links: Boolean): Int = parts.sumOf { it.count(links) }
    override fun first(links: Boolean): String? = parts.firstNotNullOfOrNull { it.first(links) }
    override fun messagesOf(connectionId: String): List<io.yamsergey.dta.protocol.network.WsMessageEntry> = parts.flatMap { it.messagesOf(connectionId) }
    override fun close() = parts.forEach { runCatching { it.close() } }
}
