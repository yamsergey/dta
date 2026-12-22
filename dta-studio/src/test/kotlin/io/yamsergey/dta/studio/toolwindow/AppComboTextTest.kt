package io.yamsergey.dta.studio.toolwindow

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.present.context.ContextEvent
import io.yamsergey.dta.present.context.ContextState
import io.yamsergey.dta.protocol.ops.AppInfo
import io.yamsergey.dta.protocol.ops.AppList
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.ops.DeviceInfo
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.DaemonSession
import io.yamsergey.dta.testing.FIXTURE_PACKAGES
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** 079 P1: what the app combo really reads at 440 and 900 px: a readable tail of the package and `paused`, never a dot. */
class AppComboTextTest : BasePlatformTestCase() {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)

    override fun tearDown() {
        try { scope.cancel(); daemon.close() } finally { super.tearDown() }
    }

    private fun stateOf(pkg: String) = listOf(
        ContextEvent.DaemonConnected("0.10.0"),
        ContextEvent.Devices(listOf(DeviceInfo("emulator-5554", "online", "sdk_gphone64_arm64"))),
        ContextEvent.Apps(AppList("emulator-5554", pkg, listOf(AppInfo(pkg, true, state = "paused")))),
    ).fold(ContextState()) { s, e -> s.reduce(e) }

    /** What the IDE leaves the bar: the window less the mascot and the title actions. */
    private fun room(window: Int) = window - 140

    fun `test the app combo reads a readable tail of the package and paused at 440 and 900 px`() {
        for (pkg in FIXTURE_PACKAGES) for (window in listOf(440, 900)) {
            val bar = ContextBar(context)
            bar.show(stateOf(pkg))
            bar.fit(room(window))
            val shown = bar.appShownText()
            val lastSegment = pkg.substringAfterLast('.')
            assertTrue("$pkg $window: '$shown' keeps the last segment whole", shown.endsWith(lastSegment))
            assertTrue("$pkg $window: '$shown' is more than the last segment's edge", shown.length > lastSegment.length)
            val last2 = pkg.split('.').takeLast(2).joinToString(".")
            // 900 px has room for two segments; 440 px for at least the last one with the ellipsis.
            if (window == 900) assertTrue("$pkg $window: '$shown' keeps two segments", shown == pkg || shown.endsWith(last2))
            assertEquals("$pkg $window: the mark", "paused", bar.appMarkText())
        }
    }

    /** The real header at 440 px leaves less than the window less 140; whatever the room, the package is cut from its start, never `chan…`. */
    fun `test however little room, the combo never cuts the package from its end`() {
        for (pkg in FIXTURE_PACKAGES) for (room in listOf(120, 160, 200, 240, 300)) {
            val bar = ContextBar(context)
            bar.show(stateOf(pkg))
            bar.fit(room)
            val shown = bar.appShownText()
            assertTrue("$pkg room $room: '$shown' is not cut from its end", !shown.endsWith("…") || shown == "…")
            assertTrue("$pkg room $room: '$shown' ends like the package", shown.isEmpty() || pkg.endsWith(shown.removePrefix("…")))
            assertEquals("$pkg room $room: the mark stays", "paused", bar.appMarkText())
        }
    }
}
