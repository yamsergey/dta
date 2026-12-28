package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.protocol.network.ArchiveDeleted
import io.yamsergey.dta.protocol.network.ArchiveListing
import io.yamsergey.dta.protocol.network.ArchiveScope
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.EntrySourceProvider
import io.yamsergey.dta.protocol.network.EpochCloseReason
import io.yamsergey.dta.protocol.network.NetworkEntry
import java.io.InputStream

/**
 * What the daemon's network history offers, whichever store holds it (feature 076): one
 * [HostStore], or a [CompositeStore] over the session store and history on disk. Epoch ids are the
 * keys; an epoch lives in exactly one store.
 */
interface HistoryStore : AutoCloseable {
    /** This store's stable id, told to devices with what it archived (066). */
    val hostId: String

    /** Set once archiving failed for lack of space or a write error; stated in every result. */
    val archivingStopped: String?

    /** Why the archive was made anew when opened (its format's rule said so), or null. */
    val startedOver: String?

    fun openEpoch(device: DeviceIdentity, packageName: String, installation: InstallationInfo, journalId: String, openedMs: Long): Epoch
    fun liveEpoch(deviceKey: String, packageName: String): Epoch?
    /** The epoch that continues [epochId] after "Keep on disk" was turned off (076), or null. Writes meant for [epochId] go there. */
    fun successorOf(epochId: String): Epoch? = null

    fun closeEpoch(epochId: String, closedMs: Long, reason: EpochCloseReason, neverReceived: Int)
    fun putEntries(epochId: String, entries: List<NetworkEntry>): Set<String>
    fun entries(epochId: String, afterSeq: Long = 0, limit: Int = Int.MAX_VALUE): List<NetworkEntry>
    fun runs(epochId: String): List<RunCount>
    /** D-310: the time of the last record of the run [runId] of [epochId] (what the app keeps as the run's end), null when it has none. */
    fun runLastMs(epochId: String, runId: String): Long?
    fun networkCount(epochId: String): Int
    fun entryCount(epochId: String): Int
    fun putBody(epochId: String, entryId: String, part: BodyPart, input: InputStream): BodyRef
    fun markNotArchived(epochId: String, entryId: String, part: BodyPart, reason: String)
    fun bodyRef(epochId: String, entryId: String, part: BodyPart): BodyRef?
    fun openBody(sha256: String): InputStream?
    fun partial(epochId: String, entryId: String, part: BodyPart): PartialBody
    fun entry(epochId: String, entryId: String): NetworkEntry?
    fun epochOf(epochIds: List<String>, entryId: String): String?
    fun timeSpan(epochId: String): Pair<Long?, Long?>
    fun waitingCount(epochId: String): Int
    fun dropPending(epochId: String, entryId: String, part: BodyPart): Int
    fun setPending(epochId: String, entryId: String, parts: List<Pair<BodyPart, Long>>)
    fun isPending(epochId: String, entryId: String, part: BodyPart): Boolean
    fun pendingBodies(epochId: String): List<Triple<String, BodyPart, Long>>
    fun countNotArchived(epochId: String): Int
    fun cursor(deviceKey: String, packageName: String): Cursor?
    fun setCursor(deviceKey: String, packageName: String, journalId: String, position: String?, lastId: String? = null)
    fun epochs(deviceKey: String, packageName: String, scope: ArchiveScope): List<Epoch>
    fun archivedCount(deviceKey: String, packageName: String): Int
    fun findArchived(deviceKey: String, packageName: String, entryId: String): Pair<Epoch, NetworkEntry>?
    fun installationOf(epochId: String): InstallationInfo?
    fun versionOf(epochId: String): String?
    fun listing(): ArchiveListing
    /** 081 (D-431): what each of the app's epochs holds that no newer copy of it holds, by epoch id: their sum counts each record once. */
    fun entriesHeldOnce(deviceKey: String, packageName: String): Map<String, Long>

    /** 081 (D-443): the bytes of the app's stored bodies, each body once. */
    fun bodyBytesHeldOnce(deviceKey: String, packageName: String): Long
    fun delete(target: DeleteTarget, dryRun: Boolean = false): ArchiveDeleted
    fun pendingWords(epochIds: List<String>, limit: Int): List<PendingWords>
    fun putWords(writes: List<WordWrite>)
    fun pendingWordCount(epochIds: List<String>): Int
    fun markDerivedPending(epochIds: List<String>)
    fun wordFingerprint(deviceKey: String, packageName: String): String?
    fun setWordFingerprint(deviceKey: String, packageName: String, fingerprint: String)
    fun wordIndexBytes(): Long

    /** Epochs as answers open them, narrowed by the query's filter and its words' need; [run] keeps only that run (071). */
    fun sources(epochIds: () -> List<String>, run: () -> RunBound?): EntrySourceProvider
    fun sources(epochIds: () -> List<String>): EntrySourceProvider = sources(epochIds) { null }
}
