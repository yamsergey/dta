package io.yamsergey.dta.sidecar.ui.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** D-400: the computer pushes its saved filters while the list is shown; the chips built again had no size until the next frame. */
class SavedRowLaidOutTest {
    /** The Android views have no JVM harness: read from the source. */
    @Test
    fun `chips built again are laid out at once`() {
        val built = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/SavedRow.kt").readText().substringAfter("flow.removeAllViews()").substringBefore("private fun chip(")
        assertTrue("flow.measure(" in built && "flow.layout(" in built)
    }
}
