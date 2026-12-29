package io.yamsergey.dta.sidecar.ui.layout

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** D-420: with the app stalled the Layout tab said nothing of it: "no capture yet", then only that nothing was captured. */
class LayoutStallTest {
    @Test
    fun `a capture that is not answered says the app may be stalled`() {
        val said = mutableListOf<String>()
        var task: Runnable? = null
        CaptureWait("Shop", { _, t -> task = t; AutoCloseable {} }) { said += it }.begin()
        task!!.run()
        assertTrue("may be stalled" in said.single(), said.single())
    }

    /** The Android views have no JVM harness: read from the sources. */
    @Test
    fun `the tab has the top bar and the banner the other tabs have`() {
        val main = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()
        assertTrue("layout?.onStatus(status)" in main, "the screen is told of the link")
        assertTrue("section == Section.LAYOUT && status.state == LinkState.RUNNING" in main, "the capture line is the subtitle only while the app answers")
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/layout/LayoutScreen.kt").readText()
        assertTrue("fun onStatus(" in screen && "dta_sidecar_note_silent" in screen)
    }
}
