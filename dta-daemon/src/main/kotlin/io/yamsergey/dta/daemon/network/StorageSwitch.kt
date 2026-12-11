package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.store.CompositeStore
import io.yamsergey.dta.daemon.store.DirRemover
import io.yamsergey.dta.daemon.store.DiskMedium
import io.yamsergey.dta.daemon.store.HostStore
import io.yamsergey.dta.daemon.store.SessionKey
import io.yamsergey.dta.daemon.store.SessionMedium
import io.yamsergey.dta.daemon.store.StoreImportException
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

    override suspend fun off(): Int = throw StorageSwitchException("starting", "turning off is not built yet")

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
         * or, with [keepOnDisk], history on disk alone.
         */
        fun start(home: File, key: SessionKey, keepOnDisk: Boolean, remover: DirRemover = DirRemover(), fault: (String) -> Unit = {}): StorageSwitch {
            io.yamsergey.dta.daemon.store.SessionStores.removeLeftover(home, remover)
            if (keepOnDisk) {
                val disk = HostStore(DiskMedium(File(home, "store")))
                return StorageSwitch(home, key, remover, fault, CompositeStore(disk), null, disk)
            }
            val session = HostStore(SessionMedium(File(home, SESSION), key), remover)
            return StorageSwitch(home, key, remover, fault, CompositeStore(session), session, null)
        }
    }
}
