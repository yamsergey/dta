package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.protocol.network.SyncedFilters
import io.yamsergey.dta.sidecar.link.FiltersApi

/** Canned synced filters: what the device holds, and the push when the computer syncs again. */
class FakeFiltersApi(var filters: SyncedFilters = SyncedFilters(), override var recorded: Boolean = false) : FiltersApi {
    var reads = 0
    var failure: Exception? = null
    private var listener: ((SyncedFilters) -> Unit)? = null

    override fun read(): SyncedFilters {
        reads++
        failure?.let { throw it }
        return filters
    }

    override fun onChanged(listener: (SyncedFilters) -> Unit): AutoCloseable? {
        if (recorded) return null
        this.listener = listener
        return AutoCloseable { if (this.listener === listener) this.listener = null }
    }

    /** The computer syncs: the file changes and the push follows. */
    fun sync(words: List<String>, at: Long = 2_000) {
        filters = SyncedFilters(words, at)
        listener?.invoke(filters)
    }

    val listening: Boolean get() = listener != null
}

/** The sidecar's own "off on this phone" set, in memory. */
class MemoryOffStore(var words: Set<String> = emptySet()) : io.yamsergey.dta.sidecar.ui.network.OffStore {
    var writes = 0
    override fun read(): Set<String> = words
    override fun write(words: Set<String>) { writes++; this.words = words }
}
