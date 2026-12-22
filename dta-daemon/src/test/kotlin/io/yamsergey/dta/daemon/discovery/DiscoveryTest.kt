package io.yamsergey.dta.daemon.discovery

import io.yamsergey.dta.daemon.adb.AdbExec
import io.yamsergey.dta.daemon.FIXTURE_PACKAGES
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ADB_DEVICES_OUTPUT = """List of devices attached
emulator-5554          device product:sdk_gphone64_arm64 model:sdk_gphone64_arm64 device:emu64a transport_id:1
R58M123ABC             offline transport_id:2
emulator-5556          unauthorized transport_id:3

"""

private const val PROC_NET_UNIX = """Num       RefCount Protocol Flags    Type St Inode Path
0000000000000000: 00000002 00000000 00010000 0001 01 52412 @dta_sidekick_io.yamsergey.dta.fixture.channel
0000000000000000: 00000002 00000000 00010000 0001 01 52413 @dta_sidekick_com.example.other
0000000000000000: 00000002 00000000 00010000 0001 01 12345 @chrome_devtools_remote_1234
0000000000000000: 00000002 00000000 00010000 0001 01 12346 @dta_sidekick_
0000000000000000: 00000002 00000000 00010000 0001 01 12347 /dev/socket/not_abstract
garbage line that should be ignored
"""

private const val FROZEN_MARK = SidekickDiscovery.FROZEN_MARK

class DiscoveryTest {

    private fun discovery(
        devicesOutput: String = ADB_DEVICES_OUTPUT,
        unixOutput: String = PROC_NET_UNIX,
        commands: MutableList<List<String>> = mutableListOf(),
    ) = SidekickDiscovery { args ->
        commands += args
        when {
            args.contains("devices") -> AdbExec.Result(0, devicesOutput, "")
            args.any { it.contains("/proc/net/unix") } -> AdbExec.Result(0, unixOutput, "")
            else -> AdbExec.Result(1, "", "unexpected: $args")
        }
    }

    @Test
    fun `lists only online devices`() {
        val devices = discovery().listDevices()
        assertEquals(listOf("emulator-5554"), devices.filter { it.state == Device.State.ONLINE }.map { it.serial })
        assertEquals(3, devices.size)
    }

    @Test
    fun `finds sidekick instances on online devices and ignores foreign or malformed sockets`() {
        val instances = discovery().listInstances()
        assertEquals(
            listOf(
                SidekickInstance("emulator-5554", "io.yamsergey.dta.fixture.channel", "52412"),
                SidekickInstance("emulator-5554", "com.example.other", "52413"),
            ),
            instances,
        )
    }

    /** D-074: the socket's inode tells a new process of the app (it ends the background backoff). */
    @Test
    fun `each instance names its socket`() {
        assertEquals(listOf("52412", "52413"), discovery().listInstances().map { it.socket })
    }

    /** D-074: a watched device is scanned with one adb shell call, no device listing. */
    @Test
    fun `one device is scanned with one adb call`() {
        val commands = mutableListOf<List<String>>()
        val instances = discovery(commands = commands).listInstances("emulator-5554")
        assertEquals(listOf("io.yamsergey.dta.fixture.channel", "com.example.other"), instances.map { it.packageName })
        assertEquals(1, commands.size, "one adb call: $commands")
        assertEquals(listOf("-s", "emulator-5554", "shell"), commands.single().take(3))
    }

    @Test
    fun `offline and unauthorized devices are never scanned`() {
        val commands = mutableListOf<List<String>>()
        discovery(commands = commands).listInstances()
        val scans = commands.filter { c -> c.any { it.contains("/proc/net/unix") } }
        assertTrue(scans.all { it.contains("emulator-5554") }, "scanned: $scans")
        assertEquals(1, scans.size)
    }

    /**
     * An app Android froze (cached, in the background) keeps its process and its listening socket but answers
     * nothing: a connect to it only times out. It is not running as far as DTA can tell, so it is not listed;
     * the next scan after it thaws lists it again.
     */
    @Test
    fun `an app the system froze is listed as paused, the others are not`() {
        val frozen = PROC_NET_UNIX + "$FROZEN_MARK\n31784 io.yamsergey.dta.fixture.channel \n"
        val d = discovery(unixOutput = frozen)
        val expected = listOf("io.yamsergey.dta.fixture.channel" to true, "com.example.other" to false)
        assertEquals(expected, d.listInstances("emulator-5554").map { it.packageName to it.paused })
        assertEquals(expected, d.listInstances().map { it.packageName to it.paused })
    }

    /** 079 US6: every built fixture, frozen on its own and all together. */
    @Test
    fun `every fixture app frozen is paused, thawed is not`() {
        for (pkg in FIXTURE_PACKAGES) {
            val unix = "Num Inode Path\n0000: 00000002 00000000 00010000 0001 01 777 @dta_sidekick_$pkg\n"
            val frozen = discovery(unixOutput = unix + "$FROZEN_MARK\n4242 $pkg \n").listInstances("emulator-5554")
            assertEquals(listOf(pkg to true), frozen.map { it.packageName to it.paused }, pkg)
            val thawed = discovery(unixOutput = unix + "$FROZEN_MARK\n").listInstances("emulator-5554")
            assertEquals(listOf(pkg to false), thawed.map { it.packageName to it.paused }, pkg)
        }
    }

    @Test
    fun `a device that cannot say what is frozen lists every socket`() {
        val d = discovery(unixOutput = PROC_NET_UNIX + "$FROZEN_MARK\n")
        assertEquals(2, d.listInstances("emulator-5554").size)
        assertEquals(2, discovery().listInstances("emulator-5554").size)
    }

    @Test
    fun `no devices means no instances, not an error`() {
        assertEquals(emptyList(), discovery(devicesOutput = "List of devices attached\n\n").listInstances())
    }

    @Test
    fun `connection key is one canonical type`() {
        val key = ConnectionKey("emulator-5554", "com.example.app")
        assertEquals("emulator-5554", key.serial)
        assertEquals("com.example.app", key.packageName)
        assertEquals(key, ConnectionKey("emulator-5554", "com.example.app"))
    }
}
