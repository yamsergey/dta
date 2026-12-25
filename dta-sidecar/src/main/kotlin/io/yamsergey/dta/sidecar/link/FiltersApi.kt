package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.FilterEvents
import io.yamsergey.dta.protocol.network.SyncedFilters
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.RpcReply
import io.yamsergey.dta.sidekick.network.filters.SyncedFiltersStore
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * The computer's saved Network filters as the device holds them (feature 081 FR-014): asked through the link while the
 * app runs, read from the same file while it does not. Only read here: the phone never sends them back.
 */
interface FiltersApi {
    /** The answer comes from the app's file: it is not running. */
    val recorded: Boolean

    /** What was last synced; no words and no time when the computer never did. */
    fun read(): SyncedFilters

    /** Calls [listener] after every sync (`network.filters.changed`); null when the app cannot push. Close it to stop. */
    fun onChanged(listener: (SyncedFilters) -> Unit): AutoCloseable?
}

/** The running app: `network_filters_get` and the pushed change. */
class LinkFiltersApi(
    private val call: (method: String, params: JsonObject?, timeoutMs: Long) -> RpcReply,
    private val events: EventHub,
) : FiltersApi {
    override val recorded: Boolean get() = false

    override fun read(): SyncedFilters =
        DtaJson.decodeFromJsonElement(SyncedFilters.serializer(), call("network_filters_get", null, CALL_MS).result)

    override fun onChanged(listener: (SyncedFilters) -> Unit): AutoCloseable? = events.add { event ->
        if (event.name == FilterEvents.CHANGED) {
            event.data?.let { runCatching { DtaJson.decodeFromJsonElement(SyncedFilters.serializer(), it) }.getOrNull() }?.let(listener)
        }
    }

    private companion object {
        const val CALL_MS = 15_000L
    }
}

/** The app's file under [root] (its network folder), read-only; the app is not woken. */
class RecordedFiltersApi(root: File) : FiltersApi {
    private val store = SyncedFiltersStore(root)
    override val recorded: Boolean get() = true
    override fun read(): SyncedFilters = store.read()
    override fun onChanged(listener: (SyncedFilters) -> Unit): AutoCloseable? = null
}
