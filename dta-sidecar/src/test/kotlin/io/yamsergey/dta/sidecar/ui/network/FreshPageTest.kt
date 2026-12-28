package io.yamsergey.dta.sidecar.ui.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * D-400, as logged on a device: a live socket's re-read drew the page again and a finger landed before the next frame had
 * laid the new rows out. The new page had no size, so nothing was under the finger: no button took the touch, no click.
 */
class FreshPageTest {
    /** A frame and its page, as far as a touch sees them: a page takes it where it has a size; the next frame gives it one. */
    private class Frame {
        var page: Pair<Int, Int>? = null
        fun add() { page = 0 to 0 }
        fun touched(x: Int, y: Int): Boolean = page.let { it != null && x < it.first && y < it.second }
    }

    @Test
    fun `a tap between a redraw and the next frame lands on the new page`() {
        val f = Frame()
        putPage(1080, 1500, add = f::add, layOut = { w, h -> f.page = w to h })
        assertTrue(f.touched(540, 200), "the new page is there for the finger at once: ${f.page}")
        assertEquals(1080 to 1500, f.page)
    }

    @Test
    fun `a frame not laid out yet is left to the next frame`() {
        var laidOut: Pair<Int, Int>? = null
        putPage(0, 0, add = {}, layOut = { w, h -> laidOut = w to h })
        assertNull(laidOut)
    }

    /** The Android views have no JVM harness: how the entry's page is drawn again is read from its source. */
    @Test
    fun `the entry's page is put up through it`() {
        val screen = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/EntryScreen.kt").readText()
        val draw = screen.substringAfter("private fun drawTab(").substringBefore("renderActions(v)")
        assertTrue("putPage(body.width, body.height" in draw && "scroll.layout(0, 0, width, height)" in draw, draw)
        assertTrue("held.touch(" in screen)
    }
}
