package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.protocol.network.SyncedFilters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The computer's saved filters on the phone (feature 081 FR-014): shown, applied by default, turned off here only. */
class SavedChipsTest {
    private val host = "-host:telemetry.example.test"
    private val health = "-url:/health"
    private val off = MemoryOffStore()
    private val api = FakeFiltersApi()
    private fun chips() = SavedChips(api, off)

    @Test
    fun `no computer ever synced means no row`() {
        val c = chips()
        c.load()
        assertNull(c.view)
        assertEquals(emptyList(), c.applied())
    }

    @Test
    fun `a sync with no filters has no row either`() {
        api.filters = SyncedFilters(emptyList(), 5)
        val c = chips()
        c.load()
        assertNull(c.view)
    }

    @Test
    fun `synced filters are all on, with the time of the sync`() {
        api.filters = SyncedFilters(listOf(host, health), 1_000)
        val c = chips()
        c.load()
        val v = c.view!!
        assertEquals(listOf(host, health), v.chips.map { it.word })
        assertTrue(v.chips.all { it.on && it.problem == null })
        assertEquals(1_000L, v.syncedAtMs)
        assertEquals(listOf(host, health), c.applied())
        assertEquals("2 saved filters on", v.summary)
    }

    @Test
    fun `turning one off is local and it stops applying, is kept, and says so`() {
        api.filters = SyncedFilters(listOf(host, health), 1)
        val c = chips()
        c.load()
        c.toggle(host)
        val v = c.view!!
        assertFalse(v.chips.first { it.word == host }.on)
        assertEquals(listOf(health), c.applied())
        assertEquals("1 saved filter on (1 off on this phone)", v.summary)
        assertEquals(setOf(host), off.words)
        c.toggle(host)
        assertTrue(c.view!!.chips.all { it.on })
        assertEquals(emptySet(), off.words)
    }

    @Test
    fun `all off reads as none on`() {
        api.filters = SyncedFilters(listOf(host), 1)
        val c = chips()
        c.load()
        c.toggle(host)
        assertEquals("0 saved filters on (1 off on this phone)", c.view!!.summary)
        assertEquals(emptyList(), c.applied())
    }

    @Test
    fun `the off choice survives a restart and a new sync`() {
        api.filters = SyncedFilters(listOf(host, health), 1)
        chips().also { it.load(); it.toggle(host) }
        val again = chips()
        again.load()
        assertEquals(listOf(health), again.applied())
        api.sync(listOf(host, health), at = 9)
        again.apply(api.filters)
        assertEquals(listOf(health), again.applied(), "a resync never undoes it")
        assertEquals(9L, again.view!!.syncedAtMs)
    }

    @Test
    fun `a filter removed on the computer is gone from the phone and its off choice with it`() {
        api.filters = SyncedFilters(listOf(host, health), 1)
        val c = chips()
        c.load()
        c.toggle(host)
        c.apply(SyncedFilters(listOf(health), 2))
        assertEquals(listOf(health), c.view!!.chips.map { it.word })
        assertEquals(emptySet(), off.words, "forgotten: it is not synced any more")
        c.apply(SyncedFilters(listOf(host, health), 3))
        assertTrue(c.view!!.chips.all { it.on }, "back from the computer, it starts on")
    }

    @Test
    fun `a filter the device cannot parse shows its problem and does not apply`() {
        api.filters = SyncedFilters(listOf("nosuchkey:1", health), 1)
        val c = chips()
        c.load()
        val bad = c.view!!.chips.first { it.word == "nosuchkey:1" }
        assertTrue(bad.problem!!.isNotBlank(), "says what is wrong")
        assertFalse(bad.on)
        assertEquals(listOf(health), c.applied())
        assertEquals("1 saved filter on (1 not applied)", c.view!!.summary)
        c.toggle("nosuchkey:1")
        assertEquals(emptySet(), off.words, "there is nothing to turn on or off")
    }

    @Test
    fun `off and not applied are both said`() {
        api.filters = SyncedFilters(listOf("nosuchkey:1", host, health), 1)
        val c = chips()
        c.load()
        c.toggle(host)
        assertEquals("1 saved filter on (1 off on this phone, 1 not applied)", c.view!!.summary)
    }

    @Test
    fun `a failed read keeps what was shown and states the failure`() {
        api.filters = SyncedFilters(listOf(host), 1)
        val c = chips()
        c.load()
        api.failure = IllegalStateException("socket closed")
        c.load()
        assertEquals(listOf(host), c.view!!.chips.map { it.word })
        assertTrue("socket closed" in c.error!!, c.error)
        api.failure = null
        c.load()
        assertNull(c.error)
    }

    @Test
    fun `the row follows a sync pushed by the app`() {
        val c = chips()
        val told = ArrayList<Int>()
        c.listen { told += c.view?.chips?.size ?: 0 }
        api.sync(listOf(host))
        api.sync(listOf(host, health))
        api.sync(emptyList())
        assertEquals(listOf(1, 2, 0), told)
        c.close()
        assertFalse(api.listening)
    }

    @Test
    fun `the sync time reads as synced HH_MM in the phone's zone`() {
        api.filters = SyncedFilters(listOf(host), 1_700_000_000_000L)
        val c = chips()
        c.load()
        assertEquals("synced 22:13", c.view!!.syncedLabel(java.util.TimeZone.getTimeZone("UTC")))
        assertEquals("synced 23:13", c.view!!.syncedLabel(java.util.TimeZone.getTimeZone("Europe/Berlin")))
    }

    @Test
    fun `no time of sync says nothing`() {
        api.filters = SyncedFilters(listOf(host), null)
        val c = chips()
        c.load()
        assertNull(c.view!!.syncedLabel(java.util.TimeZone.getTimeZone("UTC")))
    }
}
