package io.yamsergey.dta.protocol.network

import kotlinx.serialization.Serializable

/**
 * Feature 076 (the network-storage contract): where the network history is kept. One setting for the
 * whole daemon: "Keep on disk" off (the default) keeps it in a session store that only this DTA run
 * can read; on keeps it on disk.
 */
@Serializable
data class NetworkStorageStatus(
    val keepOnDisk: Boolean,
    /** Where new history goes now: `session` or `disk`. */
    val active: String,
    val onDisk: OnDiskHistory,
    /** What the history is, in a sentence a person can read. */
    val statement: String,
    /** Present in the answer to `network.storage.set` when turning on moved the session to disk. */
    val moved: StorageMoved? = null,
    /** Present in the answer to `network.storage.set` when turning off closed live epochs on disk. */
    val closedEpochs: Int? = null,
)

/** History on disk as it is now: whether `store/` exists, its size and what it holds. */
@Serializable
data class OnDiskHistory(val exists: Boolean, val bytes: Long = 0, val entries: Long = 0, val newestMs: Long? = null)

/** What turning "Keep on disk" on moved. */
@Serializable
data class StorageMoved(val entries: Long, val bodies: Long, val ms: Long)
