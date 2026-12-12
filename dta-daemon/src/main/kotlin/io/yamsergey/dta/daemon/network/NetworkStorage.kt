package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.server.ClientException
import io.yamsergey.dta.protocol.network.NetworkStorageStatus
import io.yamsergey.dta.protocol.network.OnDiskHistory
import io.yamsergey.dta.protocol.network.StorageMoved
import io.yamsergey.dta.protocol.ops.ClientErrorCodes
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** A move between the session store and history on disk that failed at [step]; nothing was changed. */
class StorageSwitchException(val step: String, val detail: String) : Exception("$step failed: $detail")

/** What turning "Keep on disk" on or off does to the stores (research R4, R5). */
interface StorageSwitching {
    /** Where new history goes now: `session` or `disk`. */
    val active: String

    /** Moves everything the session holds to disk and makes disk the active store. */
    suspend fun on(): StorageMoved

    /** Closes the live epochs on disk and starts a session store; returns how many epochs closed. */
    suspend fun off(): Int
}

/**
 * Feature 076: the daemon's storage setting and what it says. The change itself is the [switch]'s;
 * the setting is saved only when it succeeded, so a failed move leaves the state as it was.
 */
class NetworkStorage(
    private val home: File?,
    private val settings: NetworkStorageSettings,
    private val switch: StorageSwitching,
) {
    private val mutex = Mutex()
    private val listeners = CopyOnWriteArrayList<(NetworkStorageStatus) -> Unit>()

    fun onChange(listener: (NetworkStorageStatus) -> Unit) { listeners += listener }

    fun status(): NetworkStorageStatus = status(null, null)

    private fun status(moved: StorageMoved?, closed: Int?): NetworkStorageStatus {
        val keep = settings.keepOnDisk
        val disk = diskHistory()
        val statement = when {
            keep -> "History is kept on disk" + if (disk.exists) ": ${mb(disk.bytes)}." else "."
            disk.exists -> "History is kept only while DTA runs. History on disk from earlier: ${mb(disk.bytes)}, readable in Archive."
            else -> "History is kept only while DTA runs."
        }
        return NetworkStorageStatus(keep, switch.active, disk, statement, moved, closed)
    }

    /** D-190: something outside the setting changed what is on disk (history deleted): the watchers are told the new state. */
    fun changed() {
        val s = status()
        listeners.forEach { runCatching { it(s) } }
    }

    suspend fun set(keepOnDisk: Boolean): NetworkStorageStatus = mutex.withLock {
        if (keepOnDisk == settings.keepOnDisk) return status()
        var moved: StorageMoved? = null
        var closed: Int? = null
        try {
            if (keepOnDisk) moved = switch.on() else closed = switch.off()
        } catch (e: StorageSwitchException) {
            throw ClientException(ClientErrorCodes.NOT_AVAILABLE, "Keep on disk stays ${if (keepOnDisk) "off" else "on"}: ${e.step} failed: ${e.detail}")
        }
        settings.set(keepOnDisk)
        status(moved, closed).also { s -> listeners.forEach { runCatching { it(s.copy(moved = null, closedEpochs = null)) } } }
    }

    /** `store/` as it is: whether it exists, its size, and what it holds. */
    private fun diskHistory(): OnDiskHistory {
        val folder = home?.let { File(it, "store") }
        val db = folder?.let { File(it, "dta.db") }
        if (folder == null || db == null || !db.isFile) return OnDiskHistory(false)
        val bytes = folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val (entries, newest) = runCatching {
            io.yamsergey.dta.daemon.store.DiskMedium(folder).connect(db).use { c ->
                c.createStatement().use { st -> st.executeQuery("SELECT count(*), max(time_ms) FROM entry").use { r -> r.next(); r.getLong(1) to r.getLong(2).takeUnless { r.wasNull() } } }
            }
        }.getOrDefault(0L to null)
        // D-190 (066 FR-010): a store with no entry left (everything deleted) holds no history: it is gone as far as anyone reads.
        if (entries == 0L) return OnDiskHistory(false)
        return OnDiskHistory(true, bytes, entries, newest)
    }

    private fun mb(bytes: Long) = "%.1f MB".format(Locale.ROOT, bytes / 1_000_000.0)

    companion object {
        /** No files: the setting and its state live in memory; for tests and tools that have no home. */
        fun inMemory(): NetworkStorage {
            val settings = NetworkStorageSettings(null)
            return NetworkStorage(null, settings, object : StorageSwitching {
                override val active get() = if (settings.keepOnDisk) "disk" else "session"
                override suspend fun on() = StorageMoved(0, 0, 0)
                override suspend fun off() = 0
            })
        }
    }
}
