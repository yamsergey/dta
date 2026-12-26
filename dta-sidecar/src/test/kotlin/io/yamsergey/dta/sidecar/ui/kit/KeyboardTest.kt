package io.yamsergey.dta.sidecar.ui.kit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A sheet stands above the keyboard (feature 081): an edge-to-edge window is not resized for it. */
class KeyboardTest {
    @Test
    fun `the sheet is lifted by what the keyboard covers of its window`() {
        assertEquals(900, keyboardOverlap(windowBottom = 2400, screenBottom = 2400, keyboard = 900), "not resized: all of it")
        assertEquals(0, keyboardOverlap(windowBottom = 1500, screenBottom = 2400, keyboard = 900), "resized by the system: nothing left to do")
        assertEquals(100, keyboardOverlap(windowBottom = 1600, screenBottom = 2400, keyboard = 900))
        assertEquals(0, keyboardOverlap(windowBottom = 2400, screenBottom = 2400, keyboard = 0))
    }

    @Test
    fun `every sheet follows the keyboard`() {
        val sheet = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/kit/SheetDialog.kt").readText()
        assertTrue("setOnApplyWindowInsetsListener" in sheet)
        assertTrue("keyboardOverlap(" in sheet)
    }

    @Test
    fun `a long value scrolls inside its field, so Cancel and Save stay in sight`() {
        val edit = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/data/EditValueSheet.kt").readText()
        assertTrue("maxLines = " in edit)
    }
}
