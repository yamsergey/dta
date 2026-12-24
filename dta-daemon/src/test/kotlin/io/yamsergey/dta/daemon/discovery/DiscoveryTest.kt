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

/** `cmd package list packages -U`: the uid of every installed package. */
private const val PACKAGE_UIDS = """package:com.android.chrome uid:10100
package:io.yamsergey.dta.fixture.channel uid:10231
package:com.example.other uid:10232
"""

/** The line the scan prints for a frozen process: its cgroup file, which carries the uid and the pid, not the process. */
private fun frozenLine(uid: Int, pid: Int = 31784) = "/sys/fs/cgroup/apps/uid_$uid/pid_$pid/cgroup.freeze"

class DiscoveryTest {

    private fun discovery(
        devicesOutput: String = ADB_DEVICES_OUTPUT,
        unixOutput: String = PROC_NET_UNIX,
        commands: MutableList<List<String>> = mutableListOf(),
        packages: String = PACKAGE_UIDS,
    ) = SidekickDiscovery { args ->
        commands += args
        when {
            args.contains("devices") -> AdbExec.Result(0, devicesOutput, "")
            "packages" in args -> AdbExec.Result(0, packages, "")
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
        val frozen = PROC_NET_UNIX + "$FROZEN_MARK\n${frozenLine(10231)}\n"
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
            val uids = "package:$pkg uid:10231\n"
            val frozen = discovery(unixOutput = unix + "$FROZEN_MARK\n${frozenLine(10231, 4242)}\n", packages = uids).listInstances("emulator-5554")
            assertEquals(listOf(pkg to true), frozen.map { it.packageName to it.paused }, pkg)
            val thawed = discovery(unixOutput = unix + "$FROZEN_MARK\n").listInstances("emulator-5554")
            assertEquals(listOf(pkg to false), thawed.map { it.packageName to it.paused }, pkg)
        }
    }

    /** The scan never reads a process: no cmdline, environ, maps, status, no `/proc/<pid>`; a process Android froze can hang that read. */
    @Test
    fun `the scan script reads nothing of any process`() {
        val script = DeviceScan.SCRIPT
        for (word in listOf("cmdline", "environ", "maps", "status", "/proc/\$", "/proc/[0-9]", "/proc/*", "tr ")) {
            assertTrue(word !in script, "the script must not contain '$word':\n$script")
        }
        val procs = Regex("/proc/[^\\s/]+").findAll(script).map { it.value }.toSet()
        assertEquals(setOf("/proc/net"), procs, "the only /proc file read is the socket table")
        assertTrue("/proc/net/unix" in script)
        assertTrue("cgroup.freeze" in script, "the frozen set comes from the freezer's cgroup files")
    }

    @Test
    fun `the frozen set is the uids of the cgroup lines, nothing else`() {
        val scan = DeviceScan.of("table\n$FROZEN_MARK\n${frozenLine(10231)}\n${frozenLine(10232, 5)}\n${frozenLine(10231, 9)}\nnoise\n")
        assertEquals("table\n", scan.unix)
        assertEquals(setOf(10231, 10232), scan.frozenUids)
        assertEquals(emptySet(), DeviceScan.of("table\n$FROZEN_MARK\n").frozenUids)
        assertEquals(emptySet(), DeviceScan.of("table only").frozenUids)
    }

    @Test
    fun `the package to uid list is parsed`() {
        assertEquals(
            mapOf("com.android.chrome" to 10100, "io.yamsergey.dta.fixture.channel" to 10231, "com.example.other" to 10232),
            PackageUids.parse(PACKAGE_UIDS + "junk\npackage:broken uid:\n"),
        )
    }

    /** Steady state: one adb call per scan. The uid list is asked only to name a frozen app, and kept for the next scans. */
    @Test
    fun `one call per scan, the uid map is fetched once and kept`() {
        val commands = mutableListOf<List<String>>()
        val d = discovery(unixOutput = PROC_NET_UNIX + "$FROZEN_MARK\n${frozenLine(10231)}\n", commands = commands)
        repeat(3) { d.listInstances("emulator-5554") }
        assertEquals(3, commands.count { "shell" in it && it.any { a -> "/proc/net/unix" in a } })
        assertEquals(1, commands.count { "packages" in it }, "the map is fetched once: $commands")
        assertEquals(listOf("-s", "emulator-5554", "shell", "cmd", "package", "list", "packages", "-U"), commands.first { "packages" in it })
    }

    @Test
    fun `nothing frozen needs no uid map at all`() {
        val commands = mutableListOf<List<String>>()
        discovery(commands = commands).listInstances("emulator-5554")
        assertEquals(emptyList(), commands.filter { "packages" in it })
    }

    @Test
    fun `a package the map does not have yet refreshes it, at most every few seconds`() {
        var packages = "package:com.example.other uid:10232\n"
        var now = 0L
        val commands = mutableListOf<List<String>>()
        val run: (List<String>) -> AdbExec.Result = { args ->
            commands += args
            when {
                "packages" in args -> AdbExec.Result(0, packages, "")
                else -> AdbExec.Result(0, PROC_NET_UNIX + "$FROZEN_MARK\n${frozenLine(10231)}\n", "")
            }
        }
        val d = SidekickDiscovery(run, PackageUids(run) { now })
        fun paused() = d.listInstances("emulator-5554").map { it.packageName to it.paused }
        assertEquals(listOf("io.yamsergey.dta.fixture.channel" to false, "com.example.other" to false), paused())
        assertEquals(1, commands.count { "packages" in it })
        // the package is installed meanwhile, but the list was just asked: not again at once
        packages += "package:io.yamsergey.dta.fixture.channel uid:10231\n"
        paused()
        assertEquals(1, commands.count { "packages" in it }, "no second ask within the pause: $commands")
        now += PackageUids.REFRESH_PAUSE_MS
        assertEquals(listOf("io.yamsergey.dta.fixture.channel" to true, "com.example.other" to false), paused())
        assertEquals(2, commands.count { "packages" in it })
        paused()
        assertEquals(2, commands.count { "packages" in it }, "every package known: kept")
    }

    /** Feature 081 (A6): only the app's main process says whether it is paused; a frozen service of the same uid does not. */
    private fun mainPidDiscovery(frozenPids: List<Int>, pidof: String, commands: MutableList<List<String>> = mutableListOf()) = SidekickDiscovery { args ->
        commands += args
        when {
            "packages" in args -> AdbExec.Result(0, PACKAGE_UIDS, "")
            args.any { "pidof" in it } -> AdbExec.Result(0, pidof, "")
            else -> AdbExec.Result(0, PROC_NET_UNIX + "$FROZEN_MARK\n" + frozenPids.joinToString("") { frozenLine(10231, it) + "\n" }, "")
        }
    }

    @Test
    fun `a frozen secondary process of the uid does not pause the app, a frozen main process does`() {
        val pidof = "io.yamsergey.dta.fixture.channel 4000\ncom.example.other\n"
        fun paused(frozen: List<Int>) = mainPidDiscovery(frozen, pidof).listInstances("emulator-5554")
            .first { it.packageName == "io.yamsergey.dta.fixture.channel" }.paused
        assertEquals(false, paused(listOf(4100)), "a service process is frozen, the main one runs")
        assertEquals(true, paused(listOf(4000)), "the main process is frozen")
        assertEquals(true, paused(listOf(4100, 4000)), "both are frozen")
    }

    @Test
    fun `the main pid is asked by name, once per scan, only when a frozen uid owns a socket`() {
        val commands = mutableListOf<List<String>>()
        mainPidDiscovery(listOf(4100), "io.yamsergey.dta.fixture.channel 4000\n", commands).listInstances("emulator-5554")
        val asks = commands.filter { c -> c.any { "pidof" in it } }
        assertEquals(1, asks.size)
        assertTrue("io.yamsergey.dta.fixture.channel" in asks.single().last() && "com.example.other" !in asks.single().last(), "$asks")
        val none = mutableListOf<List<String>>()
        discovery(commands = none).listInstances("emulator-5554")
        assertTrue(none.none { c -> c.any { "pidof" in it } }, "nothing frozen: no pidof")
    }

    @Test
    fun `when the main pid cannot be found the freeze of the uid counts as before`() {
        val unknown = mainPidDiscovery(listOf(4100), "io.yamsergey.dta.fixture.channel\n").listInstances("emulator-5554")
        assertEquals(true, unknown.first { it.packageName == "io.yamsergey.dta.fixture.channel" }.paused)
    }

    @Test
    fun `a failed uid list lists the apps as running and does not fail the scan`() {
        val d = SidekickDiscovery { args ->
            if ("packages" in args) AdbExec.Result(1, "", "cmd: not found") else AdbExec.Result(0, PROC_NET_UNIX + "$FROZEN_MARK\n${frozenLine(10231)}\n", "")
        }
        assertEquals(listOf(false, false), d.listInstances("emulator-5554").map { it.paused })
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
