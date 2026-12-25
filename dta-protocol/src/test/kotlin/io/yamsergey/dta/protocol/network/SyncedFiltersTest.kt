package io.yamsergey.dta.protocol.network

import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SyncedFiltersTest {
    @Test
    fun `never synced has no time`() {
        assertNull(SyncedFilters().syncedAtMs)
        assertEquals(emptyList(), SyncedFilters().words)
    }

    @Test
    fun `round trips and reads a file with an unknown field`() {
        val s = SyncedFilters(listOf("-host:a.example.test"), 42)
        assertEquals(s, DtaJson.decodeFromString(SyncedFilters.serializer(), DtaJson.encodeToString(SyncedFilters.serializer(), s)))
        assertEquals(s, DtaJson.decodeFromString(SyncedFilters.serializer(), """{"words":["-host:a.example.test"],"syncedAtMs":42,"future":1}"""))
    }

    @Test
    fun `the event name is the contract's`() {
        assertEquals("network.filters.changed", FilterEvents.CHANGED)
    }
}
