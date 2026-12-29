package io.yamsergey.dta.sidecar.ui.json

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * D-400: a value read again (or read on) while shown: Formatted tore its text and cut line down and built them anew, and
 * the tree's rows were without a size until the next frame. A tap then was lost. The Android views have no JVM harness:
 * read from the sources.
 */
class RereadInPlaceTest {
    private val view = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/json/JsonView.kt").readText()
    private val update = view.substringAfter("fun update(next: JsonViewModel").substringBefore("private fun show()")

    @Test
    fun `formatted text is changed in place`() {
        assertTrue("reformat()" in update && "removeAllViews" !in update.substringAfter("reformat()").substringBefore("return"))
        val reformat = view.substringAfter("private fun reformat()", "").substringBefore("\n    }")
        assertTrue(".text = highlight(" in reformat && "removeAllViews" !in reformat)
    }

    /** Seen on a device: rows laid out between a finger's down and up lose their press, and there is no click (4 of 250 taps). */
    @Test
    fun `a ViewModel's value read again is drawn once no finger is on it`() {
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/vm/StateScreen.kt").readText()
        assertTrue("dispatchTouchEvent" in screen && "held.touch(" in screen)
        assertTrue("held.run { render() }" in screen)
    }

    @Test
    fun `the tree's rows are laid out at once`() {
        assertTrue("settle()" in update)
    }
}
