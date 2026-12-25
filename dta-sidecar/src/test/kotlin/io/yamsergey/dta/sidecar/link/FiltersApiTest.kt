package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.FilterEvents
import io.yamsergey.dta.protocol.network.SyncedFilters
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.RpcReply
import io.yamsergey.dta.sidekick.network.filters.SyncedFiltersStore
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The synced filters over the link while the app runs, from its file while it does not (feature 081 FR-014). */
class FiltersApiTest {
    @TempDir
    lateinit var dir: File

    private val events = EventHub()
    private val calls = ArrayList<String>()
    private var held = SyncedFilters(listOf("-url:/health"), 77)
    private val live = LinkFiltersApi({ method, _, _ ->
        calls += method
        RpcReply(DtaJson.encodeToJsonElement(SyncedFilters.serializer(), held))
    }, events)

    @Test
    fun `the running app answers network_filters_get`() {
        assertEquals(held, live.read())
        assertEquals(listOf("network_filters_get"), calls)
        assertEquals(false, live.recorded)
    }

    @Test
    fun `the pushed change is handed on, and only that event`() {
        val got = ArrayList<SyncedFilters>()
        val handle = live.onChanged { got += it }!!
        events.dispatch(Event("network.script.changed", 1))
        events.dispatch(Event(FilterEvents.CHANGED, 2, DtaJson.encodeToJsonElement(SyncedFilters.serializer(), SyncedFilters(listOf("a:b"), 5))))
        events.dispatch(Event(FilterEvents.CHANGED, 3, null))
        assertEquals(listOf(SyncedFilters(listOf("a:b"), 5)), got)
        handle.close()
        events.dispatch(Event(FilterEvents.CHANGED, 2, DtaJson.encodeToJsonElement(SyncedFilters.serializer(), SyncedFilters(listOf("c:d"), 6))))
        assertEquals(1, got.size)
    }

    @Test
    fun `without the app the same file is read, read-only, and there is no push`() {
        val recorded = RecordedFiltersApi(dir)
        assertEquals(SyncedFilters(), recorded.read(), "never synced")
        SyncedFiltersStore(dir).write(SyncedFilters(listOf("-host:x.example.test"), 12))
        assertEquals(SyncedFilters(listOf("-host:x.example.test"), 12), recorded.read())
        assertTrue(recorded.recorded)
        assertNull(recorded.onChanged { })
        assertEquals(listOf("saved-filters.json"), dir.list()!!.toList(), "reading wrote nothing")
    }
}
