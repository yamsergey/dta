package io.yamsergey.dta.sidecar.ui.json

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** FR-020: every row of an expanded tree is reachable by swipe, also when the tree sits in a page or a sheet that scrolls. */
class TreeTouchTest {
    @Test
    fun `a swipe the tree can follow is the tree's, one it cannot is the page's`() {
        // Finger up (dy < 0) asks for what is below.
        assertTrue(TreeTouch.keep(dy = -40f, more = { it > 0 }))
        assertFalse(TreeTouch.keep(dy = 40f, more = { it > 0 }))
        assertTrue(TreeTouch.keep(dy = 40f, more = { it < 0 }))
        assertFalse(TreeTouch.keep(dy = -40f, more = { false }))
    }

    @Test
    fun `on touch down the tree claims the gesture when it has anything to scroll to`() {
        assertTrue(TreeTouch.claim { it > 0 })
        assertTrue(TreeTouch.claim { it < 0 })
        assertFalse(TreeTouch.claim { false })
    }

    @Test
    fun `the tree's list sees the touch before its rows do`() {
        val dir = "src/main/kotlin/io/yamsergey/dta/sidecar/ui/json"
        val view = File("$dir/JsonView.kt").readText()
        assertTrue("TreeListView(context)" in view)
        assertEquals(false, "setOnTouchListener" in view, "a listener on the list is not told of touches its rows take")
        assertTrue("override fun dispatchTouchEvent" in File("$dir/TreeTouch.kt").readText())
    }
}
