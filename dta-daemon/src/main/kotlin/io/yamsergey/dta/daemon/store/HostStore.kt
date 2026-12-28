package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.protocol.network.ArchiveApp
import io.yamsergey.dta.protocol.network.ArchiveDeleted
import io.yamsergey.dta.protocol.network.ArchiveDevice
import io.yamsergey.dta.protocol.network.ArchiveEpoch
import io.yamsergey.dta.protocol.network.ArchiveInstallation
import io.yamsergey.dta.protocol.network.ArchiveListing
import io.yamsergey.dta.protocol.network.ArchiveScope
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.EpochCloseReason
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.rpc.DtaJson
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/** What makes a device the same device over time (feature 011, research R4). */
data class DeviceIdentity(val key: String, val serial: String? = null, val model: String? = null, val release: String? = null)

/** One installed build of the app, from the sidekick's identity (research R5). */
data class InstallationInfo(
    val versionName: String? = null,
    val versionCode: Long? = null,
    val lastUpdateMs: Long? = null,
    val signingSha256: String? = null,
    val buildId: String? = null,
)

data class Epoch(val id: String, val installationId: Long, val journalId: String, val openedMs: Long, val closedMs: Long? = null, val reason: EpochCloseReason? = null)

data class Cursor(
    val journalId: String,
    val position: String?,
    /** The id of the last record read at [position] (feature 046); null while no record was read. */
    val lastId: String? = null,
)

/** A body of an entry on the host: its content, or why it will never be here. */
data class BodyRef(val sha256: String?, val bytes: Long, val notArchived: String? = null)

sealed interface DeleteTarget {
    data class Epoch(val id: String) : DeleteTarget
    data class Installation(val id: Long) : DeleteTarget
    data class App(val deviceKey: String, val packageName: String) : DeleteTarget
    /** An app's archive on every device. */
    data class Package(val packageName: String) : DeleteTarget
    /** Every epoch closed before [ms]; only [packageName]'s when given (feature 066). */
    data class ClosedBefore(val ms: Long, val packageName: String? = null, val diskOnly: Boolean = false) : DeleteTarget
}

class LiveEpochException(message: String) : Exception(message)

/** The host could not store more; the live history keeps working from the device. */
class ArchivingStoppedException(message: String) : Exception(message)

/** Tells a failure to read [input] from a failure to write what was read. */
private class ReadFailures(input: InputStream) : java.io.FilterInputStream(input) {
    var failed = false
        private set

    private inline fun <T> noting(read: () -> T): T = try { read() } catch (e: IOException) { failed = true; throw e }
    override fun read(): Int = noting { super.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = noting { super.read(b, off, len) }
}

/**
 * Feature 069: entries of an epoch still waiting — a body to copy, or not finished (a call in
 * flight, a socket open). 070: one look per kind, by `entry_kind`; with OR over kinds the planner
 * walked the whole epoch (3.5 s over 1.2 million messages, the store held meanwhile).
 */
internal const val WAITING_SQL =
    """SELECT (SELECT count(DISTINCT entry_id) FROM pending_body WHERE epoch_id=?1)
            + (SELECT count(*) FROM entry e WHERE e.epoch_id=?1 AND e.kind='http' AND e.state='PENDING'
                 AND NOT EXISTS (SELECT 1 FROM pending_body p WHERE p.epoch_id=e.epoch_id AND p.entry_id=e.entry_id))
            + (SELECT count(*) FROM entry e WHERE e.epoch_id=?1 AND e.kind='ws-connection' AND e.state IN ('OPEN','CONNECTING')
                 AND NOT EXISTS (SELECT 1 FROM pending_body p WHERE p.epoch_id=e.epoch_id AND p.entry_id=e.entry_id))"""

/**
 * The daemon's network store (feature 011, research R2): every epoch of every app on every
 * device in one SQLite database, bodies by content in a [BodyStore]. The live epoch is the open
 * one; closed epochs are the archive, kept until deleted. Owner-only on disk (FR-021).
 */
class HostStore(
    internal val medium: StoreMedium,
    private val remover: DirRemover = DirRemover(),
    private val bodies: BodyStore = medium.bodyStore(remover),
    /** The DTA home this store is one of; its id is the computer's ([hostId]). */
    private val home: File? = null,
) : HistoryStore {
    /** History on disk under [root], as before feature 076. */
    constructor(root: File, bodies: BodyStore = FileBodyStore(File(root, "bodies")), remover: DirRemover = DirRemover(), home: File? = null) : this(DiskMedium(root), remover, bodies, home)

    internal val root: File get() = medium.root
    private val db: Connection

    /**
     * Feature 066: the id told to devices with what was archived. It is the DTA home's (D-421), the same in every run of
     * this computer: a session's store ends with its daemon, and the device counts what it removed by this id.
     */
    override val hostId: String by lazy { idIn(home ?: root) }

    private fun idIn(dir: File): String {
        val file = File(dir, "host-id")
        return runCatching { file.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: java.util.UUID.randomUUID().toString().also { id -> runCatching { file.writeText(id); ownerOnly(file, directory = false) } }
    }

    /** Set once archiving failed for lack of space or a write error; stated in every result. */
    @Volatile
    override var archivingStopped: String? = null
        private set

    /** Why the archive was made anew when opened (its format's rule said so), or null. */
    override var startedOver: String? = null
        private set

    init {
        hostStoresOpened.incrementAndGet()
        OwnerOnlyFiles.mkdirs(root)
        ownerOnly(root, directory = true)
        remover.resume(root)
        val file = File(root, "dta.db")
        var cleared: String? = null
        db = VersionedDatabase.open(file, SCHEMA, medium::connect, beforeStartOver = { old ->
            val entries = old.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM entry").use { it.next(); it.getLong(1) } }
            val bytes = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            cleared = ": ${"%.1f".format(java.util.Locale.ROOT, bytes / 1_000_000.0)} MB, $entries entries"
        }) { why ->
            bodies.clear()
            remover.removeLater(File(root, "partial"))
            startedOver = why + (cleared ?: "")
        }
        ownerOnly(file, directory = false)
        db.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute("PRAGMA foreign_keys=ON")
        }
    }

    @Synchronized
    override fun openEpoch(device: DeviceIdentity, packageName: String, installation: InstallationInfo, journalId: String, openedMs: Long): Epoch = tx {
        update(
            "INSERT INTO device(key, serial, model, release) VALUES (?,?,?,?) ON CONFLICT(key) DO UPDATE SET serial=excluded.serial, model=excluded.model, release=excluded.release",
            device.key, device.serial, device.model, device.release,
        )
        update(
            """INSERT INTO installation(device_key, package, version_name, version_code, last_update_ms, signing_sha256, build_id) VALUES (?,?,?,?,?,?,?)
               ON CONFLICT(device_key, package, version_name, version_code, last_update_ms, signing_sha256) DO UPDATE SET build_id=coalesce(excluded.build_id, build_id)""",
            device.key, packageName, installation.versionName, installation.versionCode, installation.lastUpdateMs, installation.signingSha256, installation.buildId,
        )
        val installationId = query(
            "SELECT id FROM installation WHERE device_key=? AND package=? AND version_name IS ? AND version_code IS ? AND last_update_ms IS ? AND signing_sha256 IS ?",
            device.key, packageName, installation.versionName, installation.versionCode, installation.lastUpdateMs, installation.signingSha256,
        ) { it.getLong(1) }.single()
        val epoch = Epoch(UUID.randomUUID().toString(), installationId, journalId, openedMs)
        update("INSERT INTO epoch(id, installation_id, journal_id, opened_ms) VALUES (?,?,?,?)", epoch.id, installationId, journalId, openedMs)
        epoch
    }

    @Synchronized
    override fun liveEpoch(deviceKey: String, packageName: String): Epoch? = query(
        "SELECT ${EPOCH_COLUMNS} FROM epoch e JOIN installation i ON e.installation_id=i.id WHERE i.device_key=? AND i.package=? AND e.closed_ms IS NULL ORDER BY e.opened_ms DESC LIMIT 1",
        deviceKey, packageName, map = ::epochOf,
    ).firstOrNull()

    @Synchronized
    override fun closeEpoch(epochId: String, closedMs: Long, reason: EpochCloseReason, neverReceived: Int) {
        update("UPDATE epoch SET closed_ms=?, close_reason=?, never_received=? WHERE id=? AND closed_ms IS NULL", closedMs, reason.name, neverReceived, epochId)
    }

    /** Adds or replaces entries of [epochId]; a new entry gets the next sequence number. Returns the ids that were new. */
    @Synchronized
    override fun putEntries(epochId: String, entries: List<NetworkEntry>): Set<String> = tx {
        val created = HashSet<String>()
        // D-272: one prepared statement of each for the whole batch, and the sequence read once: a new entry takes the next number after it.
        var seq = query("SELECT coalesce(max(seq),0) FROM entry WHERE epoch_id=?", epochId) { it.getLong(1) }.first()
        db.prepareStatement("SELECT 1 FROM entry WHERE epoch_id=? AND entry_id=?").use { exists ->
            db.prepareStatement(
                """INSERT INTO entry(epoch_id, entry_id, seq, time_ms, kind, url, status, method, host, connection_id, direction, library, run_id, state, has_body, derived, json)
                   VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                   ON CONFLICT(epoch_id, entry_id) DO UPDATE SET time_ms=excluded.time_ms, kind=excluded.kind, url=excluded.url, status=excluded.status,
                     method=excluded.method, host=excluded.host, connection_id=excluded.connection_id, direction=excluded.direction, library=excluded.library,
                     run_id=excluded.run_id, state=excluded.state, has_body=excluded.has_body, derived=excluded.derived, json=excluded.json""",
            ).use { insert ->
                entries.forEach { e ->
                    var isNew = false
                    if (e.id !in created) {
                        exists.setString(1, epochId); exists.setString(2, e.id)
                        isNew = exists.executeQuery().use { !it.next() }
                        if (isNew) created += e.id
                    }
                    val bodies = io.yamsergey.dta.protocol.network.NetworkHistoryView.bodiesOf(e)
                    val args = arrayOf<Any?>(
                        epochId, e.id, if (isNew) ++seq else seq + 1, e.timeMs, kindOf(e), urlOf(e), (e as? HttpEntry)?.status,
                        (e as? HttpEntry)?.method, urlOf(e)?.takeUnless { x -> e is WsMessageEntry }?.let(io.yamsergey.dta.protocol.network.NetworkFilterEval::hostOf),
                        connectionOf(e), (e as? WsMessageEntry)?.direction?.name, e.library, e.runId, stateOf(e),
                        if (bodies.isNotEmpty()) 1 else 0,
                        // Feature 070 (research R8): a binary body is searched as the app's schemas decode it, so its words follow them.
                        if (bodies.any { it.binary }) 1 else 0,
                        DtaJson.encodeToString(NetworkEntry.serializer(), e),
                    )
                    args.forEachIndexed { i, a -> insert.setObject(i + 1, a) }
                    insert.executeUpdate()
                }
            }
        }
        created
    }

    @Synchronized
    override fun entries(epochId: String, afterSeq: Long, limit: Int): List<NetworkEntry> = query(
        "SELECT json FROM entry WHERE epoch_id=? AND seq>? ORDER BY seq LIMIT ?", epochId, afterSeq, limit,
    ) { DtaJson.decodeFromString(NetworkEntry.serializer(), it.getString(1)) }

    @Synchronized
    override fun runLastMs(epochId: String, runId: String): Long? =
        // Read through entry_time (epoch_id, time_ms), newest first, so a run that is the newest costs nothing; one with no record reads the epoch's index once.
        query("SELECT time_ms FROM entry WHERE epoch_id=? AND run_id=? ORDER BY time_ms DESC LIMIT 1", epochId, runId) { r -> r.getLong(1) }.firstOrNull()

    /** Feature 071: the runs of [epochId] with their kept counts, newest first (by where they start). */
    @Synchronized
    override fun runs(epochId: String): List<RunCount> = query(
        "SELECT run_id, entries, links, first_seq, first_ms FROM run WHERE epoch_id=? ORDER BY first_seq DESC", epochId,
    ) { RunCount(it.getString(1), it.getInt(2), it.getInt(3), it.getLong(4), it.getLong(5)) }

    override fun entriesHeldOnce(deviceKey: String, packageName: String): Map<String, Long> = heldOnce(listOf(this), deviceKey, packageName)

    @Synchronized
    internal fun held(deviceKey: String, packageName: String): List<HeldEpoch> = query(
        "SELECT e.id, e.journal_id, e.opened_ms, e.close_reason, e.entries, e.body_bytes FROM epoch e JOIN installation i ON e.installation_id=i.id WHERE i.device_key=? AND i.package=?",
        deviceKey, packageName,
    ) { HeldEpoch(this, it.getString(1), it.getString(2), it.getLong(3), it.getString(4)?.let(EpochCloseReason::valueOf), it.getInt(5), it.getLong(6)) }

    override fun bodyBytesHeldOnce(deviceKey: String, packageName: String): Long = bodyBytesHeldOnce(listOf(this), deviceKey, packageName)

    /** Each body [epochId] has the bytes of, as `entry/part` with its size. */
    @Synchronized
    internal fun storedBodies(epochId: String, body: (String, Long) -> Unit) {
        query("SELECT entry_id, part, bytes FROM body_ref WHERE epoch_id=? AND bytes>0 AND not_archived IS NULL", epochId) { body(it.getString(1) + "/" + it.getString(2), it.getLong(3)) }
    }

    /** The record numbers (of `run:number`) [epochId] holds of [runId] from first to last, read by its write order; null when none. */
    @Synchronized
    internal fun numbers(epochId: String, runId: String): LongRange? {
        fun end(order: String) = query(
            "SELECT CAST(substr(entry_id, length(?)+2) AS INTEGER) FROM entry WHERE epoch_id=? AND run_id=? ORDER BY seq $order LIMIT 1", runId, epochId, runId,
        ) { it.getLong(1) }.firstOrNull()
        return end("ASC")?.let { first -> first..end("DESC")!! }
    }

    /** How many of [runId]'s records in [epochId] have a number in [range]; kept while the range is the same. */
    @Synchronized
    internal fun countIn(epochId: String, runId: String, range: LongRange): Long = counted.getOrPut(Triple(epochId, runId, range)) {
        query("SELECT count(*) FROM entry WHERE epoch_id=? AND run_id=? AND CAST(substr(entry_id, length(?)+2) AS INTEGER) BETWEEN ? AND ?", epochId, runId, runId, range.first, range.last) { it.getLong(1) }.first()
    }

    private val counted = java.util.concurrent.ConcurrentHashMap<Triple<String, String, LongRange>, Long>()

    /** Feature 071: entries of [epochId] that are network traffic (links are listed only when asked for). */
    @Synchronized
    override fun networkCount(epochId: String): Int = query("SELECT entries - links FROM epoch WHERE id=?", epochId) { it.getInt(1) }.firstOrNull() ?: 0

    @Synchronized
    override fun entryCount(epochId: String): Int = query("SELECT entries FROM epoch WHERE id=?", epochId) { it.getInt(1) }.firstOrNull() ?: 0

    /** Stores a body's bytes by content and refers [entryId]'s [part] to it. */
    override fun putBody(epochId: String, entryId: String, part: BodyPart, input: InputStream): BodyRef {
        archivingStopped?.let { throw ArchivingStoppedException(it) }
        val source = ReadFailures(input)
        val stored = try {
            bodies.put(source)
        } catch (e: IOException) {
            // D-315: the bytes could not be read: this body's failure, not a computer that cannot store.
            if (source.failed) throw e
            val reason = "archiving stopped: the host could not store a body (${e.message})"
            archivingStopped = reason
            throw ArchivingStoppedException(reason)
        }
        synchronized(this) {
            tx {
                update("INSERT INTO body(sha256, bytes, ref_count) VALUES (?,?,0) ON CONFLICT(sha256) DO NOTHING", stored.sha256, stored.bytes)
                val previous = query("SELECT sha256 FROM body_ref WHERE epoch_id=? AND entry_id=? AND part=?", epochId, entryId, part.name) { it.getString(1) }.firstOrNull()
                if (previous != stored.sha256) {
                    update("UPDATE body SET ref_count=ref_count+1 WHERE sha256=?", stored.sha256)
                    previous?.let { update("UPDATE body SET ref_count=ref_count-1 WHERE sha256=?", it) }
                }
                update(
                    "INSERT INTO body_ref(epoch_id, entry_id, part, sha256, bytes, not_archived) VALUES (?,?,?,?,?,NULL) ON CONFLICT(epoch_id, entry_id, part) DO UPDATE SET sha256=excluded.sha256, bytes=excluded.bytes, not_archived=NULL",
                    epochId, entryId, part.name, stored.sha256, stored.bytes,
                )
                update("DELETE FROM pending_body WHERE epoch_id=? AND entry_id=? AND part=?", epochId, entryId, part.name)
            }
        }
        return BodyRef(stored.sha256, stored.bytes)
    }

    @Synchronized
    override fun markNotArchived(epochId: String, entryId: String, part: BodyPart, reason: String): Unit = tx<Unit> {
        update("DELETE FROM pending_body WHERE epoch_id=? AND entry_id=? AND part=?", epochId, entryId, part.name)
        update(
            "INSERT INTO body_ref(epoch_id, entry_id, part, sha256, bytes, not_archived) VALUES (?,?,?,NULL,0,?) ON CONFLICT(epoch_id, entry_id, part) DO UPDATE SET not_archived=excluded.not_archived",
            epochId, entryId, part.name, reason,
        )
        Unit
    }

    @Synchronized
    override fun bodyRef(epochId: String, entryId: String, part: BodyPart): BodyRef? = query(
        "SELECT sha256, bytes, not_archived FROM body_ref WHERE epoch_id=? AND entry_id=? AND part=?", epochId, entryId, part.name,
    ) { BodyRef(it.getString(1), it.getLong(2), it.getString(3)) }.firstOrNull()

    override fun openBody(sha256: String): InputStream? = bodies.open(sha256)

    /** A body being copied in chunks: it collects until it is whole, and a disconnect resumes from its size. */
    override fun partial(epochId: String, entryId: String, part: BodyPart): PartialBody = medium.partial(partialFile(epochId, entryId, part))

    /** The pieces of copies of [epochIds] that nobody will finish: their epochs are deleted, or closed by a switch (D-315). */
    internal fun dropPartials(epochIds: List<String>) {
        File(root, "partial").listFiles()?.filter { f -> epochIds.any { f.name.startsWith(it.replace(Regex("[^A-Za-z0-9_.-]"), "_") + "-") } }?.forEach { it.delete() }
    }

    /** Where [partial] keeps its bytes. */
    internal fun partialFile(epochId: String, entryId: String, part: BodyPart): File =
        File(root, "partial/" + "$epochId-$entryId-${part.name}".replace(Regex("[^A-Za-z0-9_.-]"), "_")).apply { OwnerOnlyFiles.mkdirs(parentFile) }

    /** Feature 069: one entry of an epoch, read from disk. */
    @Synchronized
    override fun entry(epochId: String, entryId: String): NetworkEntry? =
        query("SELECT json FROM entry WHERE epoch_id=? AND entry_id=?", epochId, entryId) { DtaJson.decodeFromString(NetworkEntry.serializer(), it.getString(1)) }.firstOrNull()

    /** Feature 069: of [epochIds], the last that holds [entryId] (its latest state). */
    @Synchronized
    override fun epochOf(epochIds: List<String>, entryId: String): String? =
        epochIds.asReversed().firstOrNull { e -> query("SELECT 1 FROM entry WHERE epoch_id=? AND entry_id=?", e, entryId) { 1 }.isNotEmpty() }

    /** Feature 069: the earliest and latest entry time of an epoch. */
    @Synchronized
    override fun timeSpan(epochId: String): Pair<Long?, Long?> =
        query("SELECT min(time_ms), max(time_ms) FROM entry WHERE epoch_id=?", epochId) { r -> r.getLong(1).takeUnless { r.wasNull() } to r.getLong(2).takeUnless { r.wasNull() } }.first()

    /** Feature 069: entries of an epoch still waiting: a body to copy, or not finished (a call in flight, a socket open). */
    @Synchronized
    override fun waitingCount(epochId: String): Int = query(WAITING_SQL, epochId) { it.getInt(1) }.first()

    /** 070 E13: [part] of [entryId] is not to be copied (its record holds it). */
    @Synchronized
    override fun dropPending(epochId: String, entryId: String, part: BodyPart) =
        update("DELETE FROM pending_body WHERE epoch_id=? AND entry_id=? AND part=?", epochId, entryId, part.name)

    /** Feature 069: the bodies of [entryId] still to copy (replacing what was said before). */
    @Synchronized
    override fun setPending(epochId: String, entryId: String, parts: List<Pair<BodyPart, Long>>) = tx {
        update("DELETE FROM pending_body WHERE epoch_id=? AND entry_id=?", epochId, entryId)
        parts.forEach { (part, bytes) -> update("INSERT INTO pending_body(epoch_id, entry_id, part, bytes) VALUES (?,?,?,?)", epochId, entryId, part.name, bytes) }
    }

    @Synchronized
    override fun isPending(epochId: String, entryId: String, part: BodyPart): Boolean =
        query("SELECT 1 FROM pending_body WHERE epoch_id=? AND entry_id=? AND part=?", epochId, entryId, part.name) { 1 }.isNotEmpty()

    /** Feature 069: bodies still to copy, in first-record order, then by part. */
    @Synchronized
    override fun pendingBodies(epochId: String): List<Triple<String, BodyPart, Long>> = query(
        "SELECT p.entry_id, p.part, p.bytes, e.seq FROM pending_body p JOIN entry e ON e.epoch_id=p.epoch_id AND e.entry_id=p.entry_id WHERE p.epoch_id=?", epochId,
    ) { r -> Triple(r.getString(1), BodyPart.valueOf(r.getString(2)), r.getLong(3)) to r.getLong(4) }
        .sortedWith(compareBy({ it.second }, { it.first.second.ordinal })).map { it.first }

    @Synchronized
    override fun countNotArchived(epochId: String): Int = query("SELECT not_archived FROM epoch WHERE id=?", epochId) { it.getInt(1) }.firstOrNull() ?: 0

    @Synchronized
    override fun cursor(deviceKey: String, packageName: String): Cursor? =
        query("SELECT journal_id, position, last_id FROM cursor WHERE device_key=? AND package=?", deviceKey, packageName) { Cursor(it.getString(1), it.getString(2), it.getString(3)) }.firstOrNull()

    @Synchronized
    override fun setCursor(deviceKey: String, packageName: String, journalId: String, position: String?, lastId: String?) {
        update(
            "INSERT INTO cursor(device_key, package, journal_id, position, last_id) VALUES (?,?,?,?,?) ON CONFLICT(device_key, package) DO UPDATE SET journal_id=excluded.journal_id, position=excluded.position, last_id=excluded.last_id",
            deviceKey, packageName, journalId, position, lastId,
        )
    }

    /** Closed epochs of the app that [scope] selects; the live epoch never is. */
    @Synchronized
    override fun epochs(deviceKey: String, packageName: String, scope: ArchiveScope): List<Epoch> {
        val (clause, args) = when {
            scope.epoch != null -> "e.id=?" to listOf<Any?>(scope.epoch)
            scope.version != null -> "i.version_name=?" to listOf<Any?>(scope.version)
            scope.all == true -> "1=1" to emptyList()
            else -> "e.opened_ms<=? AND e.closed_ms>=?" to listOf<Any?>(scope.toMs ?: Long.MAX_VALUE, scope.fromMs ?: Long.MIN_VALUE)
        }
        return query(
            "SELECT $EPOCH_COLUMNS FROM epoch e JOIN installation i ON e.installation_id=i.id WHERE i.device_key=? AND i.package=? AND e.closed_ms IS NOT NULL AND $clause ORDER BY e.opened_ms",
            deviceKey, packageName, *args.toTypedArray(), map = ::epochOf,
        )
    }

    @Synchronized
    override fun archivedCount(deviceKey: String, packageName: String): Int = query(
        "SELECT count(*) FROM epoch e JOIN installation i ON e.installation_id=i.id WHERE i.device_key=? AND i.package=? AND e.closed_ms IS NOT NULL",
        deviceKey, packageName,
    ) { it.getInt(1) }.single()

    /** An entry of an archived epoch of the app, newest epoch first. */
    @Synchronized
    override fun findArchived(deviceKey: String, packageName: String, entryId: String): Pair<Epoch, NetworkEntry>? = query(
        """SELECT $EPOCH_COLUMNS, n.json FROM entry n JOIN epoch e ON n.epoch_id=e.id JOIN installation i ON e.installation_id=i.id
           WHERE i.device_key=? AND i.package=? AND e.closed_ms IS NOT NULL AND n.entry_id=? ORDER BY e.opened_ms DESC LIMIT 1""",
        deviceKey, packageName, entryId,
    ) { r -> epochOf(r) to DtaJson.decodeFromString(NetworkEntry.serializer(), r.getString(7)) }.firstOrNull()

    /** The installation an epoch belongs to. */
    @Synchronized
    override fun installationOf(epochId: String): InstallationInfo? = query(
        "SELECT i.version_name, i.version_code, i.last_update_ms, i.signing_sha256, i.build_id FROM epoch e JOIN installation i ON e.installation_id=i.id WHERE e.id=?",
        epochId,
    ) { InstallationInfo(it.getString(1), it.getLongOrNull(2), it.getLongOrNull(3), it.getString(4), it.getString(5)) }.firstOrNull()

    /** The version of the installation an epoch belongs to. */
    @Synchronized
    override fun versionOf(epochId: String): String? =
        query("SELECT i.version_name FROM epoch e JOIN installation i ON e.installation_id=i.id WHERE e.id=?", epochId) { it.getString(1) }.firstOrNull()

    @Synchronized
    override fun listing(): ArchiveListing {
        data class Row(val device: String, val serial: String?, val model: String?, val pkg: String, val inst: Long, val vName: String?, val vCode: Long?, val update: Long?, val epoch: ArchiveEpoch)
        val rows = query(
            """SELECT d.key, d.serial, d.model, i.package, i.id, i.version_name, i.version_code, i.last_update_ms,
                      e.id, e.opened_ms, e.closed_ms, e.close_reason, e.never_received,
                      e.entries, e.body_bytes
               FROM epoch e JOIN installation i ON e.installation_id=i.id JOIN device d ON i.device_key=d.key ORDER BY d.key, i.package, i.id, e.opened_ms""",
        ) { r ->
            Row(
                r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getString(6), r.getLongOrNull(7), r.getLongOrNull(8),
                ArchiveEpoch(r.getString(9), r.getLong(10), r.getLongOrNull(11), r.getString(12)?.let(EpochCloseReason::valueOf), r.getInt(14), r.getLong(15), r.getInt(13)),
            )
        }
        val devices = rows.groupBy { it.device }.map { (key, d) ->
            ArchiveDevice(key, d.first().serial, d.first().model, d.groupBy { it.pkg }.map { (pkg, a) ->
                ArchiveApp(pkg, a.groupBy { it.inst }.map { (inst, i) -> ArchiveInstallation(inst, i.first().vName, i.first().vCode, i.first().update, i.map { it.epoch }) })
            })
        }
        return ArchiveListing(devices, rows.sumOf { it.epoch.bytes })
    }

    /**
     * Deletes archived epochs; never the live one (it is cleared on the device, which archives
     * it). [dryRun] says what would be removed and removes nothing.
     */
    @Synchronized
    override fun delete(target: DeleteTarget, dryRun: Boolean): ArchiveDeleted {
        // Feature 076: "history on disk only" reaches nothing in a session store.
        if (target is DeleteTarget.ClosedBefore && target.diskOnly && medium !is DiskMedium) return ArchiveDeleted(0, 0, 0, 0)
        val ids: List<String> = when (target) {
            is DeleteTarget.Epoch -> {
                val closed = query("SELECT closed_ms FROM epoch WHERE id=?", target.id) { it.getLongOrNull(1) }
                if (closed.isNotEmpty() && closed.single() == null) {
                    throw LiveEpochException("Epoch ${target.id} is the live history; it is not deleted from the archive. Clear it on the device (dta network clear): that archives it.")
                }
                closed.map { target.id }
            }
            is DeleteTarget.Installation -> query("SELECT id FROM epoch WHERE installation_id=? AND closed_ms IS NOT NULL", target.id) { it.getString(1) }
            is DeleteTarget.App -> query(
                "SELECT e.id FROM epoch e JOIN installation i ON e.installation_id=i.id WHERE i.device_key=? AND i.package=? AND e.closed_ms IS NOT NULL",
                target.deviceKey, target.packageName,
            ) { it.getString(1) }
            is DeleteTarget.Package -> query(
                "SELECT e.id FROM epoch e JOIN installation i ON e.installation_id=i.id WHERE i.package=? AND e.closed_ms IS NOT NULL", target.packageName,
            ) { it.getString(1) }
            is DeleteTarget.ClosedBefore -> target.packageName?.let { pkg ->
                query(
                    "SELECT e.id FROM epoch e JOIN installation i ON e.installation_id=i.id WHERE i.package=? AND e.closed_ms IS NOT NULL AND e.closed_ms<?",
                    pkg, target.ms,
                ) { it.getString(1) }
            } ?: query("SELECT id FROM epoch WHERE closed_ms IS NOT NULL AND closed_ms<?", target.ms) { it.getString(1) }
        }
        if (dryRun) {
            val entries = ids.sumOf { id -> query("SELECT count(*) FROM entry WHERE epoch_id=?", id) { it.getInt(1) }.single() }
            val refs = ids.flatMap { id -> query("SELECT sha256 FROM body_ref WHERE epoch_id=? AND sha256 IS NOT NULL", id) { it.getString(1) } }.groupingBy { it }.eachCount()
            val freed = refs.filter { (sha, n) -> query("SELECT ref_count, bytes FROM body WHERE sha256=?", sha) { it.getInt(1) to it.getLong(2) }.firstOrNull()?.first == n }
            val bytes = freed.keys.sumOf { sha -> query("SELECT bytes FROM body WHERE sha256=?", sha) { it.getLong(1) }.single() }
            return ArchiveDeleted(ids.size, entries, freed.size, bytes)
        }
        var entries = 0
        val freed = mutableListOf<String>()
        tx {
            ids.forEach { id ->
                entries += query("SELECT count(*) FROM entry WHERE epoch_id=?", id) { it.getInt(1) }.single()
                query("SELECT sha256 FROM body_ref WHERE epoch_id=? AND sha256 IS NOT NULL", id) { it.getString(1) }.forEach { sha ->
                    update("UPDATE body SET ref_count=ref_count-1 WHERE sha256=?", sha)
                }
                update("DELETE FROM body_ref WHERE epoch_id=?", id)
                update("DELETE FROM pending_body WHERE epoch_id=?", id)
                update("DELETE FROM entry WHERE epoch_id=?", id)
                update("DELETE FROM epoch WHERE id=?", id)
            }
            freed += query("SELECT sha256 FROM body WHERE ref_count<=0") { it.getString(1) }
            update("DELETE FROM body WHERE ref_count<=0")
        }
        val bytes = freed.sumOf { bodies.delete(it) }
        if (ids.isNotEmpty() && medium is DiskMedium) wipe(ids)
        return ArchiveDeleted(ids.size, entries, freed.size, bytes)
    }

    /**
     * D-206: a delete leaves no byte of the deleted history in the files. Rows removed from tables stay readable in freed pages and in the
     * write-ahead log until those are rewritten, so the log is folded in and emptied, the database is rebuilt without its free pages, and the
     * log is emptied again; copies of bodies still being collected for the deleted epochs go too.
     */
    private fun wipe(epochIds: List<String>) {
        dropPartials(epochIds)
        db.createStatement().use { st ->
            st.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            st.execute("VACUUM")
            st.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        }
    }

    /**
     * Feature 076 (research R4): stops every live epoch here, in one transaction, and says what each was:
     * the device, the app, the install and the cursor, to continue the journal elsewhere.
     */
    @Synchronized
    fun closeLiveEpochs(closedMs: Long, reason: EpochCloseReason): List<LiveEpoch> = tx {
        val rows = query(
            """SELECT e.id, e.installation_id, e.journal_id, e.opened_ms, d.key, d.serial, d.model, d.release, i.package,
                      i.version_name, i.version_code, i.last_update_ms, i.signing_sha256, i.build_id
               FROM epoch e JOIN installation i ON e.installation_id=i.id JOIN device d ON d.key=i.device_key WHERE e.closed_ms IS NULL""",
        ) { r ->
            LiveEpoch(
                Epoch(r.getString(1), r.getLong(2), r.getString(3), r.getLong(4)),
                DeviceIdentity(r.getString(5), r.getString(6), r.getString(7), r.getString(8)), r.getString(9),
                InstallationInfo(r.getString(10), r.getLongOrNull(11), r.getLongOrNull(12), r.getString(13), r.getString(14)), null,
            )
        }
        rows.forEach { update("UPDATE epoch SET closed_ms=?, close_reason=? WHERE id=? AND closed_ms IS NULL", closedMs, reason.name, it.epoch.id) }
        rows.map { it.copy(cursor = cursor(it.device.key, it.packageName)) }
    }

    /** Undoes [closeLiveEpochs] for [epochIds]. */
    @Synchronized
    fun reopenEpochs(epochIds: List<String>) = tx { epochIds.forEach { update("UPDATE epoch SET closed_ms=NULL, close_reason=NULL WHERE id=?", it) } }

    /** Whether this store holds epoch [epochId]. */
    @Synchronized
    fun hasEpoch(epochId: String): Boolean = query("SELECT 1 FROM epoch WHERE id=?", epochId) { 1 }.isNotEmpty()

    /** Writes the WAL into the database file and empties it (feature 076, before the file is read by another connection). */
    @Synchronized
    fun checkpoint() {
        db.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") }
    }

    /**
     * Feature 076 (research R5): takes in everything [source] holds: devices, installations, epochs
     * (live ones stay live), entries, bodies by content, the cursors. The source is read through an
     * attached connection (its key in the attach name); its words are not copied, its entries are left
     * pending for the word indexer. It is one transaction: a failure at any [step] leaves this store as
     * it was, and removes the body files that came with the attempt. [at] hears each step's name first.
     */
    @Synchronized
    fun importFrom(source: HostStore, at: (step: String) -> Unit = {}): ImportResult {
        fun <T> step(name: String, block: () -> T): T {
            try {
                at(name)
                return block()
            } catch (e: StoreImportException) {
                throw e
            } catch (e: Exception) {
                throw StoreImportException(name, e.message ?: e.javaClass.simpleName)
            }
        }
        step("checkpointing the session") { source.checkpoint() }
        val uri = source.medium.attachUri(File(source.root, "dta.db"))
        step("attaching the session") { db.prepareStatement("ATTACH DATABASE ? AS s").use { it.setString(1, uri); it.execute() } }
        val fresh = mutableListOf<String>()
        try {
            db.autoCommit = false
            try {
                val entries = step("copying entries") { copyTables() }
                val bodyCount = step("copying bodies") {
                    val shas = query("SELECT sha256 FROM s.body") { it.getString(1) }
                    shas.forEach { sha ->
                        if (bodies.open(sha)?.also { it.close() } != null) return@forEach
                        val stream = source.openBody(sha) ?: throw IOException("the session has no body file $sha")
                        val stored = stream.use { bodies.put(it) }
                        fresh += stored.sha256
                        if (stored.sha256 != sha) throw IOException("a body file did not hold what its address says")
                    }
                    shas.size
                }
                step("committing") { db.commit() }
                return ImportResult(entries, bodyCount.toLong())
            } catch (e: Throwable) {
                runCatching { db.rollback() }
                fresh.forEach { runCatching { bodies.delete(it) } }
                throw e
            } finally {
                db.autoCommit = true
            }
        } finally {
            runCatching { db.createStatement().use { it.execute("DETACH DATABASE s") } }
        }
    }

    /**
     * D-269: when Keep on disk is turned off, the run that goes on in this (session) store keeps what it already had: the entries of the live epoch
     * [fromEpoch] of the history on disk [source], with their bodies and the bodies still to copy, are copied into [toEpoch], this store's epoch for
     * the same journal. The run's list is then the same before and after, and a later delete of the disk epoch takes nothing from it.
     */
    @Synchronized
    fun carryEpoch(source: HostStore, fromEpoch: String, toEpoch: String): Int {
        source.checkpoint()
        db.prepareStatement("ATTACH DATABASE ? AS s KEY ''").use { it.setString(1, source.medium.attachUri(File(source.root, "dta.db"))); it.execute() }
        val fresh = mutableListOf<String>()
        try {
            db.autoCommit = false
            try {
                val n = update(
                    """INSERT INTO entry(epoch_id, entry_id, seq, time_ms, kind, url, status, method, host, connection_id, direction, library, run_id, state, has_body, derived, json)
                       SELECT ?, entry_id, seq, time_ms, kind, url, status, method, host, connection_id, direction, library, run_id, state, has_body, derived, json
                       FROM s.entry WHERE epoch_id=? ORDER BY seq""",
                    toEpoch, fromEpoch,
                )
                update("INSERT OR REPLACE INTO pending_body(epoch_id, entry_id, part, bytes) SELECT ?, entry_id, part, bytes FROM s.pending_body WHERE epoch_id=?", toEpoch, fromEpoch)
                update("INSERT OR REPLACE INTO body_ref(epoch_id, entry_id, part, sha256, bytes, not_archived) SELECT ?, entry_id, part, sha256, bytes, not_archived FROM s.body_ref WHERE epoch_id=?", toEpoch, fromEpoch)
                update(
                    """INSERT INTO body(sha256, bytes, ref_count)
                       SELECT b.sha256, b.bytes, (SELECT count(*) FROM s.body_ref r WHERE r.sha256=b.sha256 AND r.epoch_id=?) FROM s.body b
                       WHERE b.sha256 IN (SELECT sha256 FROM s.body_ref WHERE epoch_id=?) ON CONFLICT(sha256) DO UPDATE SET ref_count=ref_count+excluded.ref_count""",
                    fromEpoch, fromEpoch,
                )
                query("SELECT DISTINCT sha256 FROM s.body_ref WHERE sha256 IS NOT NULL AND epoch_id=?", fromEpoch) { it.getString(1) }.forEach { sha ->
                    if (bodies.open(sha)?.also { it.close() } != null) return@forEach
                    val stream = source.openBody(sha) ?: throw IOException("history on disk has no body file $sha")
                    val stored = stream.use { bodies.put(it) }
                    fresh += stored.sha256
                    if (stored.sha256 != sha) throw IOException("a body file did not hold what its address says")
                }
                db.commit()
                return n
            } catch (e: Throwable) {
                runCatching { db.rollback() }
                fresh.forEach { runCatching { bodies.delete(it) } }
                throw e
            } finally {
                db.autoCommit = true
            }
        } finally {
            runCatching { db.createStatement().use { it.execute("DETACH DATABASE s") } }
        }
    }

    /** How many epochs are open here (the live history), of [packageName]'s app or of every app. */
    @Synchronized
    fun openEpochCount(packageName: String? = null): Int =
        if (packageName == null) query("SELECT count(*) FROM epoch WHERE closed_ms IS NULL") { it.getInt(1) }.single()
        else query("SELECT count(*) FROM epoch e JOIN installation i ON e.installation_id=i.id WHERE e.closed_ms IS NULL AND i.package=?", packageName) { it.getInt(1) }.single()

    /** The tables of the attached session, into this store; returns the entries copied. Epoch and run counts come from the triggers. */
    private fun copyTables(): Long {
        update("INSERT INTO device(key, serial, model, release) SELECT key, serial, model, release FROM s.device WHERE true ON CONFLICT(key) DO UPDATE SET serial=excluded.serial, model=excluded.model, release=excluded.release")
        update(
            """INSERT INTO installation(device_key, package, version_name, version_code, last_update_ms, signing_sha256, build_id)
               SELECT i.device_key, i.package, i.version_name, i.version_code, i.last_update_ms, i.signing_sha256, i.build_id FROM s.installation i
               WHERE NOT EXISTS (SELECT 1 FROM main.installation m WHERE m.device_key=i.device_key AND m.package=i.package AND m.version_name IS i.version_name
                 AND m.version_code IS i.version_code AND m.last_update_ms IS i.last_update_ms AND m.signing_sha256 IS i.signing_sha256)""",
        )
        update(
            """INSERT INTO epoch(id, installation_id, journal_id, opened_ms, closed_ms, close_reason, never_received, entries, links, body_bytes, not_archived)
               SELECT e.id, (SELECT m.id FROM main.installation m JOIN s.installation i ON i.id=e.installation_id
                             WHERE m.device_key=i.device_key AND m.package=i.package AND m.version_name IS i.version_name AND m.version_code IS i.version_code
                               AND m.last_update_ms IS i.last_update_ms AND m.signing_sha256 IS i.signing_sha256),
                      e.journal_id, e.opened_ms, e.closed_ms, e.close_reason, e.never_received, 0, 0, 0, 0
               FROM s.epoch e""",
        )
        val entries = update(
            """INSERT INTO entry(epoch_id, entry_id, seq, time_ms, kind, url, status, method, host, connection_id, direction, library, run_id, state, has_body, derived, json)
               SELECT epoch_id, entry_id, seq, time_ms, kind, url, status, method, host, connection_id, direction, library, run_id, state, has_body, derived, json
               FROM s.entry ORDER BY epoch_id, seq""",
        )
        update("INSERT OR REPLACE INTO pending_body(epoch_id, entry_id, part, bytes) SELECT epoch_id, entry_id, part, bytes FROM s.pending_body")
        update("INSERT INTO body(sha256, bytes, ref_count) SELECT sha256, bytes, ref_count FROM s.body WHERE true ON CONFLICT(sha256) DO UPDATE SET ref_count=ref_count+excluded.ref_count")
        update("INSERT OR REPLACE INTO body_ref(epoch_id, entry_id, part, sha256, bytes, not_archived) SELECT epoch_id, entry_id, part, sha256, bytes, not_archived FROM s.body_ref")
        update("INSERT OR REPLACE INTO cursor(device_key, package, journal_id, position, last_id) SELECT device_key, package, journal_id, position, last_id FROM s.cursor")
        update("INSERT OR REPLACE INTO word_generation(device_key, package, fingerprint) SELECT device_key, package, fingerprint FROM s.word_generation")
        return entries.toLong()
    }

    // --- Feature 070: the word index (research R5, R8)

    /** Entries of [epochIds] whose words are to be (re)written, newest first, with the change mark read. */
    @Synchronized
    override fun pendingWords(epochIds: List<String>, limit: Int): List<PendingWords> {
        if (epochIds.isEmpty()) return emptyList()
        return query(
            // CROSS JOIN: the queue drives (newest first), not a scan of the epoch.
            "SELECT p.rowid, p.mark, e.epoch_id, e.json FROM word_pending p CROSS JOIN entry e ON e.rowid=p.rowid WHERE e.epoch_id IN (${epochIds.joinToString(",") { "?" }}) ORDER BY p.rowid DESC LIMIT ?",
            *epochIds.toTypedArray(), limit,
        ) { PendingWords(it.getLong(1), it.getInt(2), it.getString(3), DtaJson.decodeFromString(NetworkEntry.serializer(), it.getString(4))) }
    }

    /** Writes the words read; a pending row changed since it was read stays pending, its words written again later. */
    @Synchronized
    override fun putWords(writes: List<WordWrite>) = tx {
        writes.forEach { w ->
            if (update("DELETE FROM word_pending WHERE rowid=? AND mark=?", w.rowid, w.mark) == 0) return@forEach
            update("DELETE FROM entry_words WHERE rowid=?", w.rowid)
            if (w.text.isNotEmpty()) update("INSERT INTO entry_words(rowid, t) VALUES (?,?)", w.rowid, w.text)
            if (w.cut) update("INSERT OR IGNORE INTO word_partial(rowid) VALUES (?)", w.rowid) else update("DELETE FROM word_partial WHERE rowid=?", w.rowid)
        }
    }

    @Synchronized
    override fun pendingWordCount(epochIds: List<String>): Int = if (epochIds.isEmpty()) 0 else query(
        "SELECT count(*) FROM word_pending p JOIN entry e ON e.rowid=p.rowid WHERE e.epoch_id IN (${epochIds.joinToString(",") { "?" }})", *epochIds.toTypedArray(),
    ) { it.getInt(1) }.single()

    /** Entries whose words depend on the app's schemas (binary bodies), pending again: the schemas changed. */
    @Synchronized
    override fun markDerivedPending(epochIds: List<String>) = tx {
        epochIds.forEach { e ->
            update("INSERT INTO word_pending(rowid, mark) SELECT rowid, 0 FROM entry WHERE epoch_id=? AND derived=1 AND true ON CONFLICT(rowid) DO UPDATE SET mark=mark+1", e)
        }
    }

    @Synchronized
    override fun wordFingerprint(deviceKey: String, packageName: String): String? =
        query("SELECT fingerprint FROM word_generation WHERE device_key=? AND package=?", deviceKey, packageName) { it.getString(1) }.firstOrNull()

    @Synchronized
    override fun setWordFingerprint(deviceKey: String, packageName: String, fingerprint: String) {
        update("INSERT INTO word_generation(device_key, package, fingerprint) VALUES (?,?,?) ON CONFLICT(device_key, package) DO UPDATE SET fingerprint=excluded.fingerprint", deviceKey, packageName, fingerprint)
    }

    /** Bytes the word index takes on disk (its FTS tables), for measurements. */
    @Synchronized
    override fun wordIndexBytes(): Long = runCatching { query("SELECT coalesce(sum(pgsize),0) FROM dbstat WHERE name LIKE 'entry_words%'") { it.getLong(1) }.single() }.getOrDefault(-1)

    /**
     * Feature 069 (research R6): connections that only read, so an answer neither waits for the
     * writer nor holds it up; each answer reads one snapshot (a read transaction).
     */
    private val readers = java.util.concurrent.LinkedBlockingQueue<Connection>()
    private val readersMade = java.util.concurrent.atomic.AtomicInteger()

    private fun reader(): Connection {
        readers.poll()?.let { return it }
        if (readersMade.incrementAndGet() <= READERS) {
            return medium.connect(File(root, "dta.db")).apply {
                createStatement().use { it.execute("PRAGMA query_only=1") }
                autoCommit = false
            }
        }
        readersMade.decrementAndGet()
        return readers.take()
    }

    /** Epochs [epochIds] (in the order their entries come) as one answer reads them; [filter] narrows the rows read. */
    fun readSource(
        epochIds: List<String>,
        filter: io.yamsergey.dta.protocol.network.NetworkFilter?,
        /** Feature 070: what an entry's words must hold; rows the word index knows lack it are not read. */
        need: io.yamsergey.dta.protocol.network.Need = io.yamsergey.dta.protocol.network.Need.Any,
        /** Feature 071: only this run of its epoch. */
        run: RunBound? = null,
    ): StoreEntrySource =
        StoreEntrySource(reader(), epochIds, PreSelection.of(filter), { c ->
            runCatching { c.rollback() }
            readers.offer(c)
        }, WordIndexSql.match(need), readPage, run, { rowsRead++ })

    /** Rows answers read (tests check what a walk reads). */
    @Volatile internal var rowsRead = 0L

    /** Rows an answer reads at a time; tests make it small. */
    internal var readPage: Int = StoreEntrySource.PAGE

    /** Feature 070: epochs [epochIds] as answers open them, narrowed by the query's filter and its words' need. */

    /** Feature 071: as [sources], only the run [run] gives (the default scope). */
    override fun sources(epochIds: () -> List<String>, run: () -> RunBound?): io.yamsergey.dta.protocol.network.EntrySourceProvider = object : io.yamsergey.dta.protocol.network.EntrySourceProvider {
        override fun open(filter: io.yamsergey.dta.protocol.network.NetworkFilter?) = readSource(epochIds(), filter, run = run())
        override fun open(filter: io.yamsergey.dta.protocol.network.NetworkFilter?, need: io.yamsergey.dta.protocol.network.Need) = readSource(epochIds(), filter, need, run())
    }

    override fun close() {
        generateSequence { readers.poll() }.forEach { runCatching { it.close() } }
        db.close()
    }

    // --- plumbing

    private fun <T> tx(block: () -> T): T {
        db.autoCommit = false
        try {
            return block().also { db.commit() }
        } catch (e: Throwable) {
            db.rollback()
            throw e
        } finally {
            db.autoCommit = true
        }
    }

    private fun update(sql: String, vararg args: Any?): Int = db.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
        st.executeUpdate()
    }

    private fun <T> query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> = db.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
    }

    private fun epochOf(r: ResultSet) = Epoch(r.getString(1), r.getLong(2), r.getString(3), r.getLong(4), r.getLongOrNull(5), r.getString(6)?.let(EpochCloseReason::valueOf))

    private fun ResultSet.getLongOrNull(i: Int): Long? = getLong(i).takeUnless { wasNull() }

    private fun kindOf(e: NetworkEntry) = when (e) {
        is HttpEntry -> "http"
        is WsConnectionEntry -> "ws-connection"
        is WsMessageEntry -> "ws-message"
        is io.yamsergey.dta.protocol.network.LinkEntry -> "link"
    }

    private fun connectionOf(e: NetworkEntry): String? = when (e) {
        is WsMessageEntry -> e.connectionId
        is WsConnectionEntry -> e.id
        else -> null
    }

    private fun stateOf(e: NetworkEntry): String? = when (e) {
        is HttpEntry -> e.state.name
        is WsConnectionEntry -> e.state.name
        else -> null
    }

    private fun urlOf(e: NetworkEntry): String? = when (e) {
        is HttpEntry -> e.url
        is WsConnectionEntry -> e.url
        is WsMessageEntry -> null
        is io.yamsergey.dta.protocol.network.LinkEntry -> e.uri
    }

    private companion object {
        const val READERS = 4
        const val EPOCH_COLUMNS = "e.id, e.installation_id, e.journal_id, e.opened_ms, e.closed_ms, e.close_reason"

        /** Feature 071 (research R2): entries per process run, kept like the epoch's counts; where the run starts (seq). */
        val RUN_STATEMENTS = listOf(
            """CREATE TABLE IF NOT EXISTS run(epoch_id TEXT NOT NULL, run_id TEXT NOT NULL, entries INTEGER NOT NULL DEFAULT 0,
               links INTEGER NOT NULL DEFAULT 0, first_seq INTEGER NOT NULL, first_ms INTEGER NOT NULL, PRIMARY KEY(epoch_id, run_id))""",
            """CREATE TRIGGER IF NOT EXISTS run_added AFTER INSERT ON entry BEGIN
               INSERT INTO run(epoch_id, run_id, entries, links, first_seq, first_ms) VALUES (NEW.epoch_id, coalesce(NEW.run_id, ''), 1, NEW.kind='link', NEW.seq, NEW.time_ms)
               ON CONFLICT(epoch_id, run_id) DO UPDATE SET entries=entries+1, links=links+(NEW.kind='link'), first_seq=min(first_seq, NEW.seq), first_ms=min(first_ms, NEW.time_ms); END""",
            """CREATE TRIGGER IF NOT EXISTS run_removed AFTER DELETE ON entry BEGIN
               UPDATE run SET entries=entries-1, links=links-(OLD.kind='link') WHERE epoch_id=OLD.epoch_id AND run_id=coalesce(OLD.run_id, '');
               DELETE FROM run WHERE epoch_id=OLD.epoch_id AND run_id=coalesce(OLD.run_id, '') AND entries<=0; END""",
        )

        /** The archive's statements at [SCHEMA]'s version; an epoch's counts are kept by triggers, so no answer counts them. */
        val CREATE = listOf(
            "CREATE TABLE IF NOT EXISTS device(key TEXT PRIMARY KEY, serial TEXT, model TEXT, release TEXT)",
            """CREATE TABLE IF NOT EXISTS installation(id INTEGER PRIMARY KEY, device_key TEXT NOT NULL REFERENCES device(key), package TEXT NOT NULL,
               version_name TEXT, version_code INTEGER, last_update_ms INTEGER, signing_sha256 TEXT, build_id TEXT,
               UNIQUE(device_key, package, version_name, version_code, last_update_ms, signing_sha256))""",
            """CREATE TABLE IF NOT EXISTS epoch(id TEXT PRIMARY KEY, installation_id INTEGER NOT NULL REFERENCES installation(id), journal_id TEXT NOT NULL,
               opened_ms INTEGER NOT NULL, closed_ms INTEGER, close_reason TEXT, never_received INTEGER NOT NULL DEFAULT 0,
               entries INTEGER NOT NULL DEFAULT 0, links INTEGER NOT NULL DEFAULT 0, body_bytes INTEGER NOT NULL DEFAULT 0, not_archived INTEGER NOT NULL DEFAULT 0)""",
            """CREATE TABLE IF NOT EXISTS entry(epoch_id TEXT NOT NULL REFERENCES epoch(id), entry_id TEXT NOT NULL, seq INTEGER NOT NULL,
               time_ms INTEGER NOT NULL, kind TEXT NOT NULL, url TEXT, status INTEGER,
               method TEXT, host TEXT, connection_id TEXT, direction TEXT, library TEXT, run_id TEXT, state TEXT, has_body INTEGER NOT NULL DEFAULT 0,
               derived INTEGER NOT NULL DEFAULT 0, json TEXT NOT NULL, PRIMARY KEY(epoch_id, entry_id))""",
            "CREATE INDEX IF NOT EXISTS entry_seq ON entry(epoch_id, seq)",
            "CREATE INDEX IF NOT EXISTS entry_time ON entry(epoch_id, time_ms)",
            // Feature 069: what a query narrows by before each entry is decided, newest first by seq.
            "CREATE INDEX IF NOT EXISTS entry_kind ON entry(epoch_id, kind, seq)",
            "CREATE INDEX IF NOT EXISTS entry_host ON entry(epoch_id, host, seq)",
            "CREATE INDEX IF NOT EXISTS entry_status ON entry(epoch_id, status, seq)",
            "CREATE INDEX IF NOT EXISTS entry_connection ON entry(epoch_id, connection_id, seq)",
            // Feature 069: bodies of finished entries not copied yet (large ones; small ones come with their records).
            "CREATE TABLE IF NOT EXISTS pending_body(epoch_id TEXT NOT NULL, entry_id TEXT NOT NULL, part TEXT NOT NULL, bytes INTEGER NOT NULL, PRIMARY KEY(epoch_id, entry_id, part))",
            "CREATE TABLE IF NOT EXISTS body(sha256 TEXT PRIMARY KEY, bytes INTEGER NOT NULL, ref_count INTEGER NOT NULL)",
            """CREATE TABLE IF NOT EXISTS body_ref(epoch_id TEXT NOT NULL, entry_id TEXT NOT NULL, part TEXT NOT NULL, sha256 TEXT, bytes INTEGER NOT NULL,
               not_archived TEXT, PRIMARY KEY(epoch_id, entry_id, part))""",
            "CREATE TABLE IF NOT EXISTS cursor(device_key TEXT NOT NULL, package TEXT NOT NULL, journal_id TEXT NOT NULL, position TEXT, last_id TEXT, PRIMARY KEY(device_key, package))",
            "CREATE TRIGGER IF NOT EXISTS entry_added AFTER INSERT ON entry BEGIN UPDATE epoch SET entries=entries+1, links=links+(NEW.kind='link') WHERE id=NEW.epoch_id; END",
            "CREATE TRIGGER IF NOT EXISTS entry_removed AFTER DELETE ON entry BEGIN UPDATE epoch SET entries=entries-1, links=links-(OLD.kind='link') WHERE id=OLD.epoch_id; END",
            """CREATE TRIGGER IF NOT EXISTS body_ref_added AFTER INSERT ON body_ref BEGIN
               UPDATE epoch SET body_bytes=body_bytes+NEW.bytes, not_archived=not_archived+(NEW.not_archived IS NOT NULL) WHERE id=NEW.epoch_id; END""",
            """CREATE TRIGGER IF NOT EXISTS body_ref_changed AFTER UPDATE ON body_ref BEGIN
               UPDATE epoch SET body_bytes=body_bytes+NEW.bytes-OLD.bytes,
                 not_archived=not_archived+(NEW.not_archived IS NOT NULL)-(OLD.not_archived IS NOT NULL) WHERE id=NEW.epoch_id; END""",
            """CREATE TRIGGER IF NOT EXISTS body_ref_removed AFTER DELETE ON body_ref BEGIN
               UPDATE epoch SET body_bytes=body_bytes-OLD.bytes, not_archived=not_archived-(OLD.not_archived IS NOT NULL) WHERE id=OLD.epoch_id; END""",
            // Feature 070 (research R1, R5): the word index. FTS holds normalised text only (contentless). What changed since its
            // row was written is pending (each change bumps the mark, so the indexer never takes a change it did not read);
            // what it holds only in part is partial. Both are always read: nothing is missed while the index catches up.
            "CREATE VIRTUAL TABLE IF NOT EXISTS entry_words USING fts5(t, content='', contentless_delete=1, detail=none, tokenize='trigram case_sensitive 1')",
            "CREATE TABLE IF NOT EXISTS word_pending(rowid INTEGER PRIMARY KEY, mark INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS word_partial(rowid INTEGER PRIMARY KEY)",
            "CREATE INDEX IF NOT EXISTS entry_derived ON entry(epoch_id) WHERE derived=1",
            "CREATE TABLE IF NOT EXISTS word_generation(device_key TEXT NOT NULL, package TEXT NOT NULL, fingerprint TEXT NOT NULL, PRIMARY KEY(device_key, package))",
            "CREATE TRIGGER IF NOT EXISTS entry_words_added AFTER INSERT ON entry BEGIN INSERT INTO word_pending(rowid, mark) VALUES (NEW.rowid, 0) ON CONFLICT(rowid) DO UPDATE SET mark=mark+1; END",
            "CREATE TRIGGER IF NOT EXISTS entry_words_changed AFTER UPDATE ON entry BEGIN INSERT INTO word_pending(rowid, mark) VALUES (NEW.rowid, 0) ON CONFLICT(rowid) DO UPDATE SET mark=mark+1; END",
            """CREATE TRIGGER IF NOT EXISTS entry_words_removed AFTER DELETE ON entry BEGIN
               DELETE FROM entry_words WHERE rowid=OLD.rowid; DELETE FROM word_pending WHERE rowid=OLD.rowid; DELETE FROM word_partial WHERE rowid=OLD.rowid; END""",
            """CREATE TRIGGER IF NOT EXISTS body_words_added AFTER INSERT ON body_ref BEGIN
               INSERT INTO word_pending(rowid, mark) SELECT rowid, 0 FROM entry WHERE epoch_id=NEW.epoch_id AND entry_id=NEW.entry_id AND true
               ON CONFLICT(rowid) DO UPDATE SET mark=mark+1; END""",
            """CREATE TRIGGER IF NOT EXISTS body_words_changed AFTER UPDATE ON body_ref BEGIN
               INSERT INTO word_pending(rowid, mark) SELECT rowid, 0 FROM entry WHERE epoch_id=NEW.epoch_id AND entry_id=NEW.entry_id AND true
               ON CONFLICT(rowid) DO UPDATE SET mark=mark+1; END""",
        ) + RUN_STATEMENTS

        /**
         * The archive's format. Version 1 (2026-11-20): an archive from before versions were kept
         * is not converted (the user's call: nothing is released). Version 2 (069): columns each
         * query narrows by and link counts; format 1 is not converted either. Version 3 (070): the word
         * index; format 2 is not converted. Version 4 (071): entries per run; format 3 is not converted.
         */
        val SCHEMA = StoreSchema(
            version = 5,
            create = CREATE,
            migrations = mapOf(
                1 to Migration.StartOver("the archive was in a format from before format versions (2026-11-20); it was cleared"),
                // Feature 069 (the user's call, 2026-11-20): columns queries narrow by; not converted.
                2 to Migration.StartOver("the archive was in format 1, from before queries read it from disk (2026-11-20); it was cleared"),
                // Feature 070 (the user's call, 2026-11-21: «давай (а)»): the word index; not converted.
                3 to Migration.StartOver("the archive was in format 2, from before the word index (2026-11-21); it was cleared"),
                // Feature 071 (the user's call, 2026-11-22: StartOver): the runs' counters; format 3 is not converted.
                4 to Migration.StartOver("the archive was in format 3, from before the runs' counters (2026-11-22); it was cleared"),
                // Feature 076 (the user's call, 2026-12-10: «A, очищаем»): history on disk is only written when kept; format 4 is cleared.
                5 to Migration.StartOver("history on disk cleared for the new storage model (076)", countsCleared = true),
            ),
        )

        fun ownerOnly(file: File, directory: Boolean) {
            runCatching {
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(if (directory) "rwx------" else "rw-------"))
            }
        }
    }
}

/** A live epoch with what continues it: its device, app, install and cursor. */
data class LiveEpoch(val epoch: Epoch, val device: DeviceIdentity, val packageName: String, val installation: InstallationInfo, val cursor: Cursor?)

/** What [HostStore.importFrom] took in. */
data class ImportResult(val entries: Long, val bodies: Long)

/** A step of taking in another store failed; nothing of it was kept. */
class StoreImportException(val step: String, val detail: String) : Exception("$step failed: $detail")

/** Stores opened by this process (tests count what a start opens). */
internal val hostStoresOpened = java.util.concurrent.atomic.AtomicInteger()

/** Feature 070: an entry whose words are to be written; [mark] is the change read. */
class PendingWords(val rowid: Long, val mark: Int, val epochId: String, val entry: NetworkEntry)

/** Feature 070: the words of one pending entry ([text] normalised; [cut] when it holds only part of them). 076: [epochId] says which store the rowid belongs to. */
data class WordWrite(val rowid: Long, val mark: Int, val text: String, val cut: Boolean, val epochId: String? = null)

/** Feature 071: one process run of an epoch as counted by the store. */
data class RunCount(val runId: String, val entries: Int, val links: Int, val firstSeq: Long, val firstMs: Long)
