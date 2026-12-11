package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.store.CompositeStore
import io.yamsergey.dta.daemon.store.DirRemover
import io.yamsergey.dta.daemon.store.DiskMedium
import io.yamsergey.dta.daemon.store.HostStore
import io.yamsergey.dta.daemon.store.SessionKey
import io.yamsergey.dta.daemon.store.SessionMedium
import io.yamsergey.dta.daemon.store.StoreImportException
import io.yamsergey.dta.protocol.network.EpochCloseReason
import io.yamsergey.dta.protocol.network.StorageMoved
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Feature 076: the daemon's stores and the switch between them. History goes to the session store
 * (`<home>/session/`, encrypted with this run's key) or, with "Keep on disk" on, to history on disk
 * (`<home>/store/`). [on] moves what the session holds to disk (research R5); a move that fails leaves
 * everything as it was and names the step.
 *
 * [fault] hears the name of each step before it runs (tests make a step fail with it).
 */
class StorageSwitch private constructor(
    private val home: File,
    private val key: SessionKey,
    private val remover: DirRemover,
    private val fault: (String) -> Unit,
    /** The history every part of the daemon reads and writes. */
    val store: CompositeStore,
    private var session: HostStore?,
    private var disk: HostStore?,
) : StorageSwitching {
    override val active: String get() = if (store.active === disk) "disk" else "session"

    internal fun sessionForTest(): HostStore = session!!

    private val diskFolder get() = File(home, "store")

    override suspend fun on(): StorageMoved = withContext(Dispatchers.IO) { store.moving { moveToDisk() } }

    private fun moveToDisk(): StorageMoved {
        val from = session ?: return StorageMoved(0, 0, 0)
        val started = System.nanoTime()
        val existed = diskFolder.exists()
        val target = try {
            disk ?: step("opening history on disk") { HostStore(DiskMedium(diskFolder)) }
        } catch (e: StorageSwitchException) {
            throw e
        }
        val result = try {
            target.importFrom(from, fault)
        } catch (e: StoreImportException) {
            if (disk == null) { runCatching { target.close() }; if (!existed) runCatching { diskFolder.deleteRecursively() } }
            throw StorageSwitchException(e.step, e.detail)
        }
        disk = target
        store.switchTo(target)
        session = null
        runCatching { from.close() }
        remover.removeLater(File(home, SESSION))
        return StorageMoved(result.entries, result.bodies, (System.nanoTime() - started) / 1_000_000)
    }

    internal fun diskForTest(): HostStore = disk!!

    override suspend fun off(): Int = withContext(Dispatchers.IO) { store.moving { moveToSession() } }

    /** Research R4: the live epochs on disk stop (STORAGE_SWITCHED); a new session continues each journal from the same cursor. */
    private fun moveToSession(): Int {
        val onDisk = disk?.takeIf { store.active === it } ?: return 0
        val now = System.currentTimeMillis()
        val fresh = step("starting a session store") {
            io.yamsergey.dta.daemon.store.SessionStores.removeLeftover(home, remover)
            HostStore(SessionMedium(File(home, SESSION), key), remover)
        }
        fun undo() {
            runCatching { fresh.close() }
            remover.removeLater(File(home, SESSION))
        }
        val closed = try {
            step("closing live epochs") { onDisk.closeLiveEpochs(now, EpochCloseReason.STORAGE_SWITCHED) }
        } catch (e: StorageSwitchException) {
            undo()
            throw e
        }
        val successors = try {
            step("carrying the history over") {
                closed.associate { live ->
                    val next = fresh.openEpoch(live.device, live.packageName, live.installation, live.epoch.journalId, now)
                    // Bodies still to copy: their entries go on in the new epoch (as read, latest state) with the same bodies pending,
                    // so the copy loop finishes them there; the entry on disk stays, and a walk gives it once.
                    val waiting = onDisk.pendingBodies(live.epoch.id).groupBy({ it.first }, { it.second to it.third })
                    val carried = waiting.keys.mapNotNull { onDisk.entry(live.epoch.id, it) }
                    if (carried.isNotEmpty()) fresh.putEntries(next.id, carried)
                    waiting.forEach { (entryId, parts) -> fresh.setPending(next.id, entryId, parts) }
                    live.cursor?.let { fresh.setCursor(live.device.key, live.packageName, it.journalId, it.position, it.lastId) }
                    live.epoch.id to next
                }
            }
        } catch (e: StorageSwitchException) {
            runCatching { onDisk.reopenEpochs(closed.map { it.epoch.id }) }
            undo()
            throw e
        }
        session = fresh
        store.switchTo(fresh, listOf(fresh, onDisk), successors)
        return closed.size
    }

    private fun <T> step(name: String, block: () -> T): T = try {
        fault(name)
        block()
    } catch (e: Exception) {
        throw StorageSwitchException(name, e.message ?: e.javaClass.simpleName)
    }

    companion object {
        const val SESSION = "session"

        /**
         * Opens the stores of a start: the session store with a new key, after removing any leftover;
         * or, with [keepOnDisk], history on disk alone. [openedDisk] is history on disk the caller already opened (at the
         * daemon's start, to clear an old format): it is used, not opened again.
         */
        fun start(home: File, key: SessionKey, keepOnDisk: Boolean, remover: DirRemover = DirRemover(), fault: (String) -> Unit = {}, openedDisk: HostStore? = null): StorageSwitch {
            io.yamsergey.dta.daemon.store.SessionStores.removeLeftover(home, remover)
            if (keepOnDisk) {
                val disk = HostStore(DiskMedium(File(home, "store")))
                return StorageSwitch(home, key, remover, fault, CompositeStore(disk), null, disk)
            }
            val session = HostStore(SessionMedium(File(home, SESSION), key), remover)
            // History on disk from earlier stays readable (research R4).
            val disk = openedDisk ?: File(home, "store").takeIf { File(it, "dta.db").isFile }?.let { HostStore(DiskMedium(it)) }
            return StorageSwitch(home, key, remover, fault, CompositeStore(session, listOfNotNull(session, disk)), session, disk)
        }
    }
}
