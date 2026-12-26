package io.yamsergey.dta.run

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** T019: the device commands' output, as recorded from an emulator. */
class AdbDeviceActionsTest {

    private fun listing(vararg components: String) = buildString {
        appendLine("${components.size} activities found:")
        components.forEachIndexed { i, c ->
            appendLine("  Activity #$i:")
            appendLine("    priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true")
            appendLine("    $c")
        }
    }

    @Test
    fun `the launcher activity is the app's own, never the sidecar's icon`() {
        val own = "io.example.shop/.MainActivity"
        val sidecar = "io.example.shop/io.yamsergey.dta.sidecar.ui.Launcher"
        assertEquals(own, AdbDeviceActions.parseLauncher(listing(own, sidecar)))
        assertEquals(own, AdbDeviceActions.parseLauncher(listing(sidecar, own)))
        assertEquals("io.example.shop/com.other.Start", AdbDeviceActions.parseLauncher(listing(sidecar, "io.example.shop/com.other.Start")))
    }

    @Test
    fun `of several launchers of the app the first is started, and with only the sidecar's there is none`() {
        assertEquals("io.example.shop/.MainActivity", AdbDeviceActions.parseLauncher(listing("io.example.shop/.MainActivity", "io.example.shop/.Second")))
        assertNull(AdbDeviceActions.parseLauncher(listing("io.example.shop/io.yamsergey.dta.sidecar.ui.Launcher")))
        assertNull(AdbDeviceActions.parseLauncher("No activities found\n"))
        assertNull(AdbDeviceActions.parseLauncher(""))
    }

    @Test
    fun `am start succeeds, or says why not`() {
        val ok = """
            Stopping: io.example.shop
            Starting: Intent { cmp=io.example.shop/.MainActivity }
            Status: ok
            LaunchState: COLD
            Activity: io.example.shop/.MainActivity
            TotalTime: 512
            WaitTime: 515
            Complete
        """.trimIndent()
        assertEquals(LaunchOutcome.Started(restarted = false), AdbDeviceActions.parseStart(ok, 0))
        val missing = "Starting: Intent { cmp=io.example.shop/.Nope }\nError type 3\nError: Activity class {io.example.shop/io.example.shop.Nope} does not exist.\n"
        assertEquals(LaunchOutcome.Failed("Activity class {io.example.shop/io.example.shop.Nope} does not exist."), AdbDeviceActions.parseStart(missing, 0))
        assertEquals(LaunchOutcome.Failed("Security exception: Permission Denial"), AdbDeviceActions.parseStart("Security exception: Permission Denial\n", 255))
    }

    @Test
    fun `getprop ro build version sdk gives the API level or nothing`() {
        assertEquals(37, AdbDeviceActions.parseApi("37\n"))
        assertNull(AdbDeviceActions.parseApi("\n"))
        assertNull(AdbDeviceActions.parseApi("error: device offline\n"))
    }

    @Test
    fun `pidof gives a pid or nothing`() {
        assertEquals(4242L, AdbDeviceActions.parsePid("4242\n"))
        assertEquals(4242L, AdbDeviceActions.parsePid("4242 4250\n"))
        assertNull(AdbDeviceActions.parsePid("\n"))
    }

    @Test
    fun `whether the sidecar has an icon of its own is read from the same listing`() {
        val own = "io.example.shop/.MainActivity"
        assertEquals(true, AdbDeviceActions.parseSidecarIcon(listing(own, "io.example.shop/io.yamsergey.dta.sidecar.ui.Launcher")))
        assertEquals(false, AdbDeviceActions.parseSidecarIcon(listing(own)))
        assertNull(AdbDeviceActions.parseSidecarIcon("No activities found"))
    }
}
