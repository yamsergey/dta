package io.yamsergey.dta.daemon

import io.yamsergey.dta.daemon.adb.AdbExec
import io.yamsergey.dta.daemon.adb.AdbTimeoutException
import io.yamsergey.dta.daemon.server.Selector
import io.yamsergey.dta.protocol.ops.Scope
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DtaDaemonOpsTest {
    private val unix = """
        Num       RefCount Protocol Flags    Type St Inode Path
        0000000000000000: 00000002 00000000 00010000 0001 01 12345 @dta_sidekick_com.example.shop
        0000000000000000: 00000002 00000000 00010000 0001 01 12346 @dta_sidekick_com.example.news
    """.trimIndent()

    private fun daemon(adb: (List<String>) -> AdbExec.Result) =
        DtaDaemon(runAdb = adb, adbPath = "/fake/adb", dataDir = Files.createTempDirectory("dta").toFile())

    private val fake: (List<String>) -> AdbExec.Result = { args ->
        when {
            args == listOf("devices", "-l") -> AdbExec.Result(0, "List of devices attached\nemulator-5554 device product:x model:Pixel_8\nR5CT unauthorized\n", "")
            args.takeLast(2) == listOf("getprop", "ro.product.model") -> AdbExec.Result(0, "Pixel 8\n", "")
            args.any { "/proc/net/unix" in it } -> AdbExec.Result(0, unix, "")
            "dumpsys" in args -> AdbExec.Result(0, "mCurrentFocus=Window{1 u0 com.example.shop/com.example.shop.Main}", "")
            else -> AdbExec.Result(0, "", "")
        }
    }

    @Test
    fun `devices with state and model`() {
        val devices = daemon(fake).devices()
        assertEquals(listOf("emulator-5554", "R5CT"), devices.map { it.serial })
        assertEquals("online", devices[0].state)
        assertEquals("Pixel 8", devices[0].model)
        assertEquals("unauthorized", devices[1].state)
        assertEquals(null, devices[1].model)
    }

    /** A second device that answers nothing: adb lists it, every shell on it times out. */
    private val withHung: (List<String>) -> AdbExec.Result = { args ->
        when {
            args == listOf("devices", "-l") -> AdbExec.Result(0, "List of devices attached\nemulator-5554 device\nemulator-5556 device\n", "")
            "emulator-5556" in args -> throw AdbTimeoutException("Timed out: adb -s emulator-5556 shell")
            else -> fake(args)
        }
    }

    @Test
    fun `a device that hangs does not fail the list of devices, it has no model`() {
        assertEquals(listOf("emulator-5554" to "Pixel 8", "emulator-5556" to null), daemon(withHung).devices().map { it.serial to it.model })
    }

    @Test
    fun `a command aimed at one device asks only that one`() {
        val asked = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val d = daemon { args -> asked += args; withHung(args) }
        val selector = Selector(d::deviceStates, d::apps)
        assertEquals("com.example.shop", selector.resolve(Scope.APP, "emulator-5554", null).pkg)
        assertEquals(emptyList(), asked.filter { "emulator-5556" in it })
        assertEquals(emptyList(), asked.filter { "getprop" in it }, "choosing a device needs no model")
    }

    @Test
    fun `apps with DTA inside and the foreground flag`() {
        val apps = daemon(fake).apps("emulator-5554")
        assertEquals("com.example.shop", apps.foreground)
        assertEquals(listOf("com.example.shop" to true, "com.example.news" to false), apps.apps.map { it.packageName to it.foreground })
    }

    /** 079 US6: a frozen app stays in the list, as paused; the others are running. Every fixture app. */
    @Test
    fun `apps lists an app Android froze with state paused, the others running`() {
        for (pkg in FIXTURE_PACKAGES) {
            val table = unix + "\n0000000000000000: 00000002 00000000 00010000 0001 01 12400 @dta_sidekick_$pkg"
            val adb: (List<String>) -> AdbExec.Result = { args ->
                when {
                    args.any { "/proc/net/unix" in it } -> AdbExec.Result(0, table + "\n${io.yamsergey.dta.daemon.discovery.SidekickDiscovery.FROZEN_MARK}\n/sys/fs/cgroup/apps/uid_10777/pid_777/cgroup.freeze\n", "")
                    "packages" in args -> AdbExec.Result(0, "package:$pkg uid:10777\npackage:com.example.shop uid:10001\n", "")
                    else -> fake(args)
                }
            }
            val apps = daemon(adb).apps("emulator-5554")
            assertEquals(
                listOf("com.example.shop" to "running", "com.example.news" to "running", pkg to "paused"),
                apps.apps.map { it.packageName to it.state }, pkg,
            )
            assertEquals(null, apps.apps.single { it.state == "paused" }.connectError, "$pkg: the state says it, no connect error")
        }
    }

    /** 079 D2: a layout of a paused app fails at once with the paused text; it never falls back to the screen of whatever is in front. */
    @Test
    fun `layout of a paused app fails with the paused text, for every fixture`() {
        for (pkg in FIXTURE_PACKAGES) {
            val table = unix + "\n0000000000000000: 00000002 00000000 00010000 0001 01 12400 @dta_sidekick_$pkg"
            val seen = mutableListOf<List<String>>()
            val adb: (List<String>) -> AdbExec.Result = { args ->
                seen += args
                when {
                    args.any { "/proc/net/unix" in it } -> AdbExec.Result(0, table + "\n${io.yamsergey.dta.daemon.discovery.SidekickDiscovery.FROZEN_MARK}\n/sys/fs/cgroup/apps/uid_10777/pid_777/cgroup.freeze\n", "")
                    "packages" in args -> AdbExec.Result(0, "package:$pkg uid:10777\npackage:com.example.shop uid:10001\n", "")
                    else -> fake(args)
                }
            }
            val e = assertFailsWith<io.yamsergey.dta.daemon.adb.AppPausedException> { runBlocking { daemon(adb).layout("emulator-5554", pkg) } }
            assertEquals(pkg, e.app)
            assertEquals(emptyList(), seen.filter { "uiautomator" in it || "dump" in it }, "$pkg: no fallback")
        }
    }

    @Test
    fun `adb unavailable is reported, not thrown at construction`() {
        val d = DtaDaemon.withoutAdb("adb not found — set ANDROID_HOME", Files.createTempDirectory("dta").toFile())
        assertEquals(false, d.adbInfo().available)
        assertEquals("adb not found — set ANDROID_HOME", d.adbInfo().reason)
        assertFailsWith<AdbUnavailableException> { d.devices() }
        runBlocking { d.shutdown() }
    }

    @Test
    fun `DTA_ADB wins and a wrong one is named`() {
        assertEquals("/x/adb", AdbExec.resolveAdb(env = mapOf("DTA_ADB" to "/x/adb", "PATH" to "/usr/bin"), fileExists = { it == "/x/adb" || it == "/usr/bin/adb" }))
        val e = kotlin.runCatching { AdbExec.resolveAdb(env = mapOf("DTA_ADB" to "/nope/adb"), fileExists = { false }) }.exceptionOrNull()!!
        kotlin.test.assertTrue("DTA_ADB=/nope/adb" in e.message!!, e.message)
        val none = kotlin.runCatching { AdbExec.resolveAdb(env = emptyMap(), fileExists = { false }) }.exceptionOrNull()!!
        kotlin.test.assertTrue("looked in DTA_ADB, ANDROID_HOME, ANDROID_SDK_ROOT and PATH" in none.message!!, none.message)
    }
}
