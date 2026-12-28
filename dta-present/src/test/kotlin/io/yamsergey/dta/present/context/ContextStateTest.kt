package io.yamsergey.dta.present.context

import io.yamsergey.dta.present.StatementKind
import io.yamsergey.dta.protocol.ops.AppConnectionEvent
import io.yamsergey.dta.protocol.ops.AppInfo
import io.yamsergey.dta.protocol.ops.AppList
import io.yamsergey.dta.protocol.ops.AppRule
import io.yamsergey.dta.protocol.ops.DeviceInfo
import io.yamsergey.dta.protocol.ops.DeviceRule
import io.yamsergey.dta.protocol.ops.SelectionStatement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContextStateTest {

    private val pixel = DeviceInfo("emulator-5554", "online", "Pixel 8")
    private val shop = AppList("emulator-5554", "com.example.shop", listOf(AppInfo("com.example.shop", true)))

    private fun ready(vararg events: ContextEvent) =
        (listOf(ContextEvent.DaemonConnected("0.10.0 (build 2026-10-29T10:00:00Z)"), ContextEvent.Devices(listOf(pixel)), ContextEvent.Apps(shop)) + events)
            .fold(ContextState()) { s, e -> s.reduce(e) }

    @Test
    fun `one device and the foreground app are chosen automatically`() {
        val state = ready()
        assertEquals("emulator-5554", state.device)
        assertEquals(DeviceRule.ONLY_DEVICE, state.deviceRule)
        assertEquals("com.example.shop", state.app)
        assertEquals(AppRule.FOREGROUND, state.appRule)
        assertEquals(Connection.UNKNOWN, state.connection)
    }

    @Test
    fun `a named choice is kept as the person's`() {
        val state = ready(ContextEvent.AppChosen("com.example.shop"))
        assertEquals(AppRule.NAMED, state.appRule)
        assertEquals(DeviceRule.ONLY_DEVICE, state.deviceRule, "the device is still the only one")
        val result = ready(ContextEvent.Selected(SelectionStatement("emulator-5554", DeviceRule.NAMED, "com.example.shop", AppRule.NAMED)))
        assertEquals(DeviceRule.NAMED to AppRule.NAMED, result.deviceRule to result.appRule)
    }

    @Test
    fun `app connection events drive the connection, for the chosen app only`() {
        var state = ready(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "connected")))
        assertEquals(Connection.CONNECTED, state.connection)
        assertNull(state.banner)
        state = state.reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.other", "ended")))
        assertEquals(Connection.CONNECTED, state.connection)
        state = state.reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "refused", "sidekick 0.9.40 speaks protocol 0, this daemon 1")))
        assertEquals(Connection.REFUSED, state.connection)
        assertTrue("protocol 0" in state.banner!!.text, state.banner!!.text)
        // The daemon's reason names its own remedy (spec 001 FR-003): no second, vaguer one after it.
        state = state.reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "refused", "the app's dta-sidekick 0.9.28 is an older build; this daemon is 0.10.0 — remove the explicit dta-sidekick dependency; then rebuild")))
        assertTrue(state.banner!!.text.endsWith("then rebuild"), state.banner!!.text)
        state = state.reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "refused", "sidekick 0.9.40 speaks protocol 0, this daemon 1")))
        state = state.reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "ended")))
        assertEquals(Connection.ENDED, state.connection)
        assertTrue("ended" in state.banner!!.text)
    }

    @Test
    fun `a project sidekick of another version is said before the app starts, and not once the app is connected`() {
        val reason = "the project's dta-sidekick 0.9.39 differs from DTA 0.10.0 — remove the explicit dta-sidekick dependency; then rebuild"
        var state = ready(ContextEvent.Injection(InjectionOutcome.PROJECT_VERSION_DIFFERS, reason))
        assertEquals(StatementKind.DEGRADED, state.banner!!.kind)
        assertTrue(reason in state.banner!!.text, state.banner!!.text)
        state = state.reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "connected")))
        assertNull(state.banner)
    }

    @Test
    fun `a foreground app without DTA names the injection outcome and the next step`() {
        val plain = AppList("emulator-5554", "com.example.plain", emptyList())
        var state = ready(ContextEvent.Apps(plain))
        assertEquals("com.example.plain", state.app)
        assertEquals(Connection.NO_DTA, state.connection)
        assertTrue("Run the app's debug build from Android Studio" in state.banner!!.text, state.banner!!.text)

        state = state.reduce(ContextEvent.Injection(InjectionOutcome.OFF, null))
        assertTrue("Injection is off" in state.banner!!.text, state.banner!!.text)
        state = state.reduce(ContextEvent.Injection(InjectionOutcome.UNRESOLVED, "Could not find io.github.yamsergey:dta-sidekick:0.10.0"))
        assertTrue("Could not find" in state.banner!!.text, state.banner!!.text)
        assertEquals(StatementKind.DEGRADED, state.banner!!.kind)
        state = state.reduce(ContextEvent.Injection(InjectionOutcome.NOT_RUN, null))
        assertTrue("did not run the DTA init script" in state.banner!!.text, state.banner!!.text)
    }

    @Test
    fun `injection reads as one line for the Daemon tab`() {
        assertEquals("on — the last build has not been reported yet", ready().injectionLine)
        assertEquals("off", ready(ContextEvent.Injection(InjectionOutcome.OFF, null)).injectionLine)
        assertEquals("on — injected", ready(ContextEvent.Injection(InjectionOutcome.INJECTED, null)).injectionLine)
        assertEquals("on — unresolved: Could not find x", ready(ContextEvent.Injection(InjectionOutcome.UNRESOLVED, "Could not find x")).injectionLine)
        // 081: the sidecar is stated after the sidekick, only when there is something to say.
        assertEquals("on — injected · dta-sidecar 1.0.3", ready(ContextEvent.Injection(InjectionOutcome.INJECTED, null, sidecar = "1.0.3")).injectionLine)
        assertEquals("on — injected", ready(ContextEvent.Injection(InjectionOutcome.INJECTED, null, sidecar = null)).injectionLine)
    }

    @Test
    fun `daemon replacement, conflict and start failure surface with cause and next step`() {
        var state = ready().reduce(ContextEvent.DaemonReplaced("0.10.1 (build 2026-11-01T10:00:00Z)"))
        assertEquals(DaemonPhase.REPLACED, state.daemon.phase)
        assertTrue("0.10.1" in state.banner!!.text && "reconnect" in state.banner!!.text.lowercase(), state.banner!!.text)
        state = state.reduce(ContextEvent.DaemonConnected("0.10.1 (build 2026-11-01T10:00:00Z)"))
        assertEquals(DaemonPhase.CONNECTED, state.daemon.phase)
        assertNull(state.banner)

        val conflict = ready().reduce(ContextEvent.DaemonConflict("The running DTA daemon is 0.11.0, newer than this plugin's 0.10.0. Update the plugin, or stop the daemon with 'dta daemon stop'."))
        assertEquals(DaemonPhase.CONFLICT, conflict.daemon.phase)
        assertEquals(StatementKind.FAILED, conflict.banner!!.kind)
        assertTrue("Update the plugin" in conflict.banner!!.text)
        assertEquals("Retry", conflict.banner!!.action, "after 'dta daemon stop' the plugin connects without an IDE restart")

        val failed = ContextState().reduce(ContextEvent.DaemonFailed("The DTA daemon did not start; see /home/.dta/daemon/daemon.log"))
        assertTrue("daemon.log" in failed.banner!!.text)
        assertEquals("Retry", failed.banner!!.action)
    }

    @Test
    fun `a stopped daemon is started from the banner, and no app connection is shown under it`() {
        val connected = ready(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "connected")))
        assertEquals("● connected", connected.connectionLine?.text)
        val stopped = connected.reduce(ContextEvent.DaemonFailed("The DTA daemon stopped: stopped by a client (cli).", action = "Start"))
        assertEquals("Start", stopped.banner!!.action)
        assertNull(stopped.connectionLine, "the app's connection went with the daemon")
        val again = stopped.reduce(ContextEvent.DaemonConnected("0.10.0 (build 2026-10-29T10:00:00Z)"))
        assertNull(again.connectionLine, "known again only when the daemon says so")
    }

    @Test
    fun `under a daemon conflict or replacement no app connection is shown (D-102)`() {
        val connected = ready(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "connected")))
        assertEquals("● connected", connected.connectionLine?.text)
        val conflict = connected.reduce(ContextEvent.DaemonConflict("Another DTA daemon took the port."))
        assertNull(conflict.connectionLine, "the app's connection went with the daemon: nothing says connected under the conflict banner")
        val replaced = connected.reduce(ContextEvent.DaemonReplaced("0.11.0"))
        assertNull(replaced.connectionLine, "the replaced daemon's connection is not the new one's")
        val again = conflict.reduce(ContextEvent.DaemonConnected("0.10.0 (build 2026-10-29T10:00:00Z)"))
            .reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "connected")))
        assertEquals("● connected", again.connectionLine?.text, "connected again once the daemon reports it")
        val noDta = ready(ContextEvent.Apps(AppList("emulator-5554", "com.example.plain", emptyList())))
            .reduce(ContextEvent.DaemonConflict("Another DTA daemon took the port."))
        assertEquals("● no DTA", noDta.connectionLine?.text, "what the app itself is (no DTA inside) does not depend on the daemon")
    }

    // D-210 (D-143 V4): an app DTA has seen connect is not "without DTA" while its new process has not connected yet (am start -S).
    @Test
    fun `an app that connected before is not without DTA while its restarted process is not on the list yet`() {
        val connected = ready(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "connected")))
        val restarting = connected
            .reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "ended")))
            .reduce(ContextEvent.Apps(AppList("emulator-5554", "com.example.shop", emptyList())))
        assertTrue(restarting.connection != Connection.NO_DTA, "an app seen with DTA is starting again: ${restarting.connection}")
        val back = restarting.reduce(ContextEvent.Apps(shop))
        assertTrue(back.connection != Connection.NO_DTA)
        // an app never seen with DTA that is not on the list is without it
        val never = ready().reduce(ContextEvent.Apps(AppList("emulator-5554", "com.example.plain", emptyList())))
        assertEquals(Connection.NO_DTA, never.connection)
    }

    @Test
    fun `changing device or app resets what depended on the old one`() {
        val before = ready(
            ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "connected")),
        )
        val after = before.reduce(ContextEvent.AppChosen("com.example.other"))
        assertEquals("com.example.other", after.app)
        assertEquals(Connection.UNKNOWN, after.connection)
        assertEquals(before.generation + 1, after.generation, "views re-query on a new generation")

        val noDevice = after.reduce(ContextEvent.Devices(emptyList()))
        assertNull(noDevice.device)
        assertNull(noDevice.app)
        assertTrue("No device" in noDevice.banner!!.text, noDevice.banner!!.text)
    }

    @Test
    fun `several devices wait for a choice and say so`() {
        val other = DeviceInfo("emulator-5556", "online", "Pixel Fold")
        val state = ContextState().reduce(ContextEvent.DaemonConnected("0.10.0")).reduce(ContextEvent.Devices(listOf(pixel, other)))
        assertNull(state.device)
        assertTrue("Choose a device" in state.banner!!.text, state.banner!!.text)
        assertEquals("emulator-5556", state.reduce(ContextEvent.DeviceChosen("emulator-5556")).device)
    }

    @Test
    fun `the connection reads at a glance - green when connected, red when lost or refused`() {
        fun line(state: String, reason: String? = null) =
            ready(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", state, reason))).connectionLine!!
        assertEquals(ConnectionLine("● connected", "live", null), line("connected"))
        assertEquals(ConnectionLine("● lost", "status-server", "socket closed"), line("lost", "socket closed"))
        assertEquals("status-server", line("refused").token)
        assertEquals("ink-muted", line("ended").token)
        assertNull(ready().connectionLine, "nothing reported yet: nothing shown")
        val noDta = ready(ContextEvent.Apps(AppList("emulator-5554", "com.example.plain", emptyList())))
        assertEquals(ConnectionLine("● no DTA", "caveat", null), noDta.connectionLine)
        assertNotNull(io.yamsergey.dta.present.Tokens["live"])
    }

    private val fixtures = listOf(
        "io.yamsergey.dta.fixture.channel", "io.yamsergey.dta.fixture.plain", "io.yamsergey.dta.apps.weather.hilt",
        "io.yamsergey.dta.apps.weather.metro", "io.yamsergey.dta.apps.broker.koin",
    )

    /** 079 US6, per fixture app: paused is its own state, amber, with a banner that is not "Run it again". */
    @Test
    fun `a paused app reads paused in background, narrow paused, in the caveat tone, with a banner without an action`() {
        for (pkg in fixtures) {
            val front = AppList("emulator-5554", pkg, listOf(AppInfo(pkg, true)))
            val state = ready(ContextEvent.Apps(front), ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", pkg, "connected")))
                .reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", pkg, "paused", "frozen by Android in the background")))
            assertEquals(Connection.PAUSED, state.connection, pkg)
            assertEquals(ConnectionLine("● paused in background", "caveat", "frozen by Android in the background", short = "● paused"), state.connectionLine, pkg)
            val banner = state.banner!!
            assertEquals(StatementKind.PAUSED, banner.kind, pkg)
            assertEquals("$pkg is paused by Android in the background. It resumes by itself when you open the app; traffic captured so far stays here.", banner.text)
            assertEquals("Paused by Android in the background. It resumes when you open the app; traffic so far stays here.", banner.short)
            assertNull(banner.action)
            assertTrue("Run it again" !in banner.text && "Run it again" !in banner.short!!)
            // Thawed: connected again, no banner.
            val back = state.reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", pkg, "resumed")))
            assertEquals(Connection.CONNECTED, back.connection, pkg)
            assertNull(back.banner, pkg)
            // Gone while paused: ended, as today.
            val gone = state.reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", pkg, "ended")))
            assertEquals(Connection.ENDED, gone.connection, pkg)
            assertEquals(StatementKind.PROCESS_ENDED, gone.banner!!.kind)
        }
    }

    @Test
    fun `an apps list that says an app is paused sets paused, and the states are kept for the combo`() {
        for (pkg in fixtures) {
            val list = AppList("emulator-5554", pkg, listOf(AppInfo(pkg, true, state = "paused"), AppInfo("com.example.shop", false)))
            val state = ready(ContextEvent.Apps(list))
            assertEquals(pkg, state.app)
            assertEquals(Connection.PAUSED, state.connection, pkg)
            assertEquals("paused", state.appMark(pkg))
            assertNull(state.appMark("com.example.shop"))
            // The same app listed running again (the resumed event was missed): no longer paused.
            val running = state.reduce(ContextEvent.Apps(AppList("emulator-5554", pkg, listOf(AppInfo(pkg, true)))))
            assertEquals(Connection.UNKNOWN, running.connection, pkg)
            assertNull(running.appMark(pkg))
        }
    }

    @Test
    fun `paused and resumed events keep the combo marks of the app`() {
        val a = ready(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "paused")))
        assertEquals("paused", a.appMark("com.example.shop"))
        assertNull(a.reduce(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", "com.example.shop", "resumed"))).appMark("com.example.shop"))
    }

    @Test
    fun `the empty state of a tab that needs the live app says paused, with what comes back`() {
        assertEquals("The app is paused by Android in the background. Its screen and views come back when you open the app.", PausedTexts.title("screen and views"))
        assertEquals("The app is paused by Android in the background. Its objects come back when you open the app.", PausedTexts.title("objects"))
        assertEquals("The app is paused by Android in the background. Its data come back when you open the app.", PausedTexts.title("data"))
        assertEquals("Network history stays readable meanwhile.", PausedTexts.hint)
    }

    @Test
    fun `an app that connected before it was chosen reads connected once chosen`() {
        val other = "com.example.other"
        var state = ready(ContextEvent.AppConnection(AppConnectionEvent("emulator-5554", other, "connected")))
        assertEquals(Connection.UNKNOWN, state.connection)
        state = state.reduce(ContextEvent.AppChosen(other))
        assertEquals(other, state.app)
        assertEquals(Connection.CONNECTED, state.connection)
    }

    private val launcher = AppList("emulator-5554", "com.android.launcher3", emptyList(), foregroundHome = true)

    /** D-426: a daemon started again knows nothing of a stopped app; the plugin saw it with DTA. */
    @Test
    fun `a stopped app that had DTA stays chosen and is said not running, never without DTA`() {
        for (chosen in listOf(emptyList(), listOf(ContextEvent.AppChosen("com.example.shop")))) {
            val state = ready(*chosen.toTypedArray(), ContextEvent.DaemonFailed("gone", "Retry"), ContextEvent.DaemonConnected("x"), ContextEvent.Apps(launcher))
            assertEquals("com.example.shop", state.app, "$chosen")
            assertEquals(Connection.ENDED, state.connection, "$chosen")
            assertEquals("com.example.shop is not running. Run it again to see it live.", state.banner!!.text, "$chosen")
        }
    }

    /** D-427: after an IDE restart the app it showed last is chosen, though it is stopped and nothing lists it. */
    @Test
    fun `the remembered app is chosen when no app with DTA is in front`() {
        val state = listOf(ContextEvent.DaemonConnected("x"), ContextEvent.Devices(listOf(pixel)), ContextEvent.Apps(launcher))
            .fold(ContextState(rememberedApp = "com.example.shop")) { s, e -> s.reduce(e) }
        assertEquals("com.example.shop", state.app)
        assertEquals(Connection.ENDED, state.connection)
        val followed = state.reduce(ContextEvent.Apps(AppList("emulator-5554", "com.example.other", listOf(AppInfo("com.example.other", true)))))
        assertEquals("com.example.other", followed.app, "a running app with DTA in front is followed")
    }

    @Test
    fun `the app running again is not said not running, and one running without DTA is said so`() {
        val stopped = ready(ContextEvent.Apps(launcher))
        val back = stopped.reduce(ContextEvent.Apps(shop))
        assertEquals("com.example.shop" to Connection.UNKNOWN, back.app to back.connection)
        val without = stopped.reduce(ContextEvent.Apps(AppList("emulator-5554", "com.example.shop", emptyList())))
        assertEquals(Connection.NO_DTA, without.connection, "it is in front, so it runs, and no DTA answers in it")
    }

    @Test
    fun `the app's DTA screen in front of a dead app is not an app without DTA`() {
        val state = listOf(ContextEvent.DaemonConnected("x"), ContextEvent.Devices(listOf(pixel)), ContextEvent.Apps(AppList("emulator-5554", "com.example.shop", emptyList(), foregroundSidecar = true)))
            .fold(ContextState()) { s, e -> s.reduce(e) }
        assertEquals("com.example.shop" to Connection.ENDED, state.app to state.connection)
    }
}

/** Feature 057 (US4): a system window in front does not switch the app away. */
class ContextFrontTest {
    private val pixel = DeviceInfo("emulator-5554", "online", "Pixel 8")
    private fun apps(foreground: String?, vararg withDta: String) = AppList("emulator-5554", foreground, withDta.map { AppInfo(it, it == foreground) })
    private fun ready(vararg events: ContextEvent) =
        (listOf(ContextEvent.DaemonConnected("0.10.0"), ContextEvent.Devices(listOf(pixel))) + events).fold(ContextState()) { s, e -> s.reduce(e) }

    @Test
    fun `the launcher in front keeps the app with DTA and says so`() {
        val before = ready(ContextEvent.Apps(apps("com.example.shop", "com.example.shop")))
        val launcher = before.reduce(ContextEvent.Apps(apps("com.google.android.apps.nexuslauncher", "com.example.shop")))
        assertEquals("com.example.shop", launcher.app)
        assertEquals(before.generation, launcher.generation, "nothing is reset")
        assertEquals("com.google.android.apps.nexuslauncher is in front of com.example.shop", launcher.frontLine)
        assertTrue(launcher.connection != Connection.NO_DTA)
        val back = launcher.reduce(ContextEvent.Apps(apps("com.example.shop", "com.example.shop")))
        assertNull(back.frontLine)
    }

    @Test
    fun `another app with DTA in front is followed, as before`() {
        val s = ready(ContextEvent.Apps(apps("com.example.shop", "com.example.shop", "com.example.bank")))
            .reduce(ContextEvent.Apps(apps("com.example.bank", "com.example.shop", "com.example.bank")))
        assertEquals("com.example.bank", s.app)
        assertNull(s.frontLine)
    }

    @Test
    fun `a named app keeps its choice and names what is in front`() {
        val s = ready(ContextEvent.Apps(apps("com.example.shop", "com.example.shop")), ContextEvent.AppChosen("com.example.shop"))
            .reduce(ContextEvent.Apps(apps("com.android.permissioncontroller", "com.example.shop")))
        assertEquals("com.android.permissioncontroller is in front of com.example.shop", s.frontLine)
    }
}
