package io.yamsergey.dta.studio.network

import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 076 C1: the "Keep on disk" switch is the daemon's `network.storage`, followed with `.watch` and changed with `.set` over the plugin's connection. */
class NetworkStorageControllerTest {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest fun tearDown() { scope.cancel(); daemon.close() }

    private val ide = lazy { runBlocking { daemon.connect(ClientKind.IDE).client } }
    private suspend fun until(check: () -> Boolean) = withTimeout(5_000) { while (!check()) kotlinx.coroutines.delay(20) }

    @Test
    fun `it follows the daemon, off at first, and watching`() = runBlocking<Unit> {
        val c = NetworkStorageController({ ide.value }, scope)
        assertNull(c.state.value.status, "nothing known before the first answer")
        assertEquals(false, c.state.value.watching)
        c.follow()
        until { c.state.value.watching }
        assertEquals(false, c.state.value.status!!.keepOnDisk)
        assertEquals("session", c.state.value.status!!.active)
        assertNull(c.state.value.error)
    }

    @Test
    fun `turning it on and off changes the daemon's setting and shows it, whoever changes it`() = runBlocking<Unit> {
        val c = NetworkStorageController({ ide.value }, scope)
        c.follow()
        until { c.state.value.watching }
        c.set(true)
        until { c.state.value.status?.keepOnDisk == true }
        assertEquals("disk", c.state.value.status!!.active)
        // Another IDE window (the settings page) changes it: the watch brings it here.
        val other = daemon.connect(ClientKind.IDE).client
        other.call("network.storage.set", buildJsonObject { put("keepOnDisk", false) })
        until { c.state.value.status?.keepOnDisk == false }
        assertEquals(true, c.state.value.watching)
        assertNull(c.state.value.error)
    }

    @Test
    fun `a refused change is shown as the daemon says it, and nothing changes`() = runBlocking<Unit> {
        val cli = daemon.connect(ClientKind.CLI).client
        val c = NetworkStorageController({ cli }, scope)
        c.refresh()
        until { c.state.value.status != null }
        c.set(true)
        until { c.state.value.error != null }
        assertTrue("Only the DTA plugin can change where history is kept" in c.state.value.error!!, c.state.value.error)
        assertEquals(false, c.state.value.status!!.keepOnDisk)
    }

    @Test
    fun `with no daemon it says so`() = runBlocking<Unit> {
        val c = NetworkStorageController({ null }, scope, waitMs = 0)
        c.set(true)
        until { c.state.value.error != null }
        assertTrue("daemon" in c.state.value.error!!.lowercase())
    }

    @Test
    fun `the toggle's texts are the mockup's`() {
        assertEquals("Keep on disk", KeepOnDiskToggle.TEXT)
        assertEquals("Keep on disk: also save this history in the DTA home, so it survives DTA restarts. Off: kept only while DTA runs.", KeepOnDiskToggle.TOOLTIP)
    }

    @Test
    fun `with no daemon the switch says nothing until the developer clicks it`() = runBlocking<Unit> {
        val reported = mutableListOf<String>()
        val c = NetworkStorageController({ null }, scope, waitMs = 50)
        val toggle = KeepOnDiskToggle(c) { reported += it }
        c.refresh().join()
        val follow = c.follow()
        kotlinx.coroutines.delay(200)
        follow.cancel()
        repeat(3) { toggle.reportFailedChange() }
        assertTrue(reported.isEmpty(), "no notification without a click: $reported")
        assertNull(c.state.value.failedChange)

        c.set(true).join()
        toggle.reportFailedChange()
        assertEquals(1, reported.size, "a click with no daemon is told once: $reported")
        toggle.reportFailedChange()
        assertEquals(1, reported.size)
    }
}
