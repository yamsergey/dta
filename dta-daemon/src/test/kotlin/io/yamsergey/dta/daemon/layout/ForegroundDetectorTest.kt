package io.yamsergey.dta.daemon.layout

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull

class ForegroundDetectorTest {

    @Test
    fun `extracts foreground package from recorded dumpsys focus`() {
        val text = javaClass.getResource("/dumpsys/window_focus.txt")!!.readText()
        assertEquals("io.yamsergey.dta.fixture.channel", ForegroundDetector.parseForegroundPackage(text))
    }

    @Test
    fun `parses mCurrentFocus with slash-separated activity`() {
        val text = "  mCurrentFocus=Window{abc u0 com.example.app/com.example.app.MainActivity}"
        assertEquals("com.example.app", ForegroundDetector.parseForegroundPackage(text))
    }

    @Test
    fun `tells the on-device DTA screen from the app's own`() {
        fun focus(activity: String) = ForegroundDetector.parseSidecarInFront("  mCurrentFocus=Window{abc u0 com.example.app/$activity}")
        assertTrue(focus("io.yamsergey.dta.sidecar.ui.MainActivity"))
        assertTrue(focus("io.yamsergey.dta.sidecar.ui.Launcher"))
        assertFalse(focus("com.example.app.MainActivity"))
        assertFalse(ForegroundDetector.parseSidecarInFront(""))
    }

    @Test
    fun `malformed or empty output yields null, not a crash`() {
        assertNull(ForegroundDetector.parseForegroundPackage(""))
        assertNull(ForegroundDetector.parseForegroundPackage("mCurrentFocus=null"))
        assertNull(ForegroundDetector.parseForegroundPackage("garbage without focus line"))
    }

    /** D-426: the home screen in front is told from an app in front, by what answers the home key. */
    @Test
    fun `tells the home screen from an app`() {
        val asked = mutableListOf<List<String>>()
        val detector = ForegroundDetector { args ->
            asked += args
            io.yamsergey.dta.daemon.adb.AdbExec.Result(0, "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\ncom.google.android.apps.nexuslauncher/.NexusLauncherActivity\n", "")
        }
        assertTrue(detector.isHome("s", "com.google.android.apps.nexuslauncher"))
        assertFalse(detector.isHome("s", "com.example.app"))
        assertEquals(1, asked.size, "the home app is asked once, not at every apps list")
    }
}
