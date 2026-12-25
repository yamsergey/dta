package io.yamsergey.dta.protocol.network

import kotlinx.serialization.Serializable

/**
 * Feature 081 (FR-014): the computer's saved Network filters (043) for one app, copied one way onto its
 * device by the daemon (`network_filters_set`) and read back by the sidecar (`network_filters_get`). [words]
 * are filter words of the query language as 043 saves them; [syncedAtMs] is when the computer last synced
 * (null: it never did, so the sidecar shows no row).
 */
@Serializable
data class SyncedFilters(val words: List<String> = emptyList(), val syncedAtMs: Long? = null) {
    companion object {
        /** The most words one sync carries, and the longest one. */
        const val MAX_WORDS = 200
        const val MAX_WORD_CHARS = 500
    }
}

object FilterEvents {
    /** Pushed to every session after a sync: `{words, syncedAtMs}` as [SyncedFilters]. */
    const val CHANGED = "network.filters.changed"
}
