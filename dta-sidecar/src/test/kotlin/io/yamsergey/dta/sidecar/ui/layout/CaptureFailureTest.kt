package io.yamsergey.dta.sidecar.ui.layout

import io.yamsergey.dta.sidecar.bridge.CaptureMeta
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A capture that failed takes nothing away: the latest kept one stays on screen under the reason. */
class CaptureFailureTest {
    private val source = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/layout/LayoutScreen.kt").readText()
    private fun meta(id: String, error: String? = null) = CaptureMeta(id, 1, null, error)

    @Test
    fun `under a failed capture the latest good one is shown`() {
        val kept = listOf(meta("3", "no screen"), meta("2", "frozen"), meta("1"))
        assertEquals("1", captureToShow("3", kept))
        assertEquals("1", captureToShow("1", kept))
        assertNull(captureToShow("2", listOf(meta("2", "frozen"))))
    }

    @Test
    fun `a capture that did not come in time does not drop the one on screen`() {
        assertFalse("loaded = null; render()" in source)
    }

    @Test
    fun `the computer line is not said under a failure`() {
        assertTrue("if (failure == null) addView(ui.label(context.getString(io.yamsergey.dta.sidecar.R.string.dta_sidecar_computer_line)" in source)
    }

    @Test
    fun `under a failure the kept capture's notes are said to be the earlier one's`() {
        assertEquals("Previous capture, 21:27:05:", keptHeading("Another app was in front.", "21:27:05"))
        assertNull(keptHeading(null, "21:27:05"))
        assertTrue(source.indexOf("keptHeading(failure") in 0 until source.indexOf("(listOfNotNull(l.note) + model.notes)"))
    }
}
