package io.yamsergey.dta.sidecar.ui.json

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The graph inside a scrolling page (user feedback on a phone): it keeps the gesture from the parent while it pans or pinches, and while it has room to pan. */
class GraphTouchTest {
    private fun move(scaling: Boolean = false, panning: Boolean = false, roomX: Boolean = true, roomY: Boolean = true, dx: Float = 0f, dy: Float = 10f) =
        GraphTouch.disallowParent(GraphTouch.Phase.MOVE, scaling, panning, roomX, roomY, dx, dy)

    @Test
    fun `a touch down claims the gesture at once, before the parent can take a vertical swipe`() {
        assertTrue(GraphTouch.disallowParent(GraphTouch.Phase.DOWN, false, false, roomX = false, roomY = false, dx = 0f, dy = 0f))
    }

    @Test
    fun `while panning or pinching the parent stays out`() {
        assertTrue(move(panning = true, roomX = false, roomY = false))
        assertTrue(move(scaling = true, roomX = false, roomY = false))
    }

    @Test
    fun `a vertical swipe on a graph with vertical room is the graph's, also inside a vertical scroller`() {
        assertTrue(move(dx = 1f, dy = 30f, roomY = true, roomX = false))
    }

    @Test
    fun `a sideways swipe on a graph with sideways room is the graph's, also inside a horizontal scroller`() {
        assertTrue(move(dx = 30f, dy = 1f, roomX = true, roomY = false))
    }

    @Test
    fun `a swipe in a direction the graph has no room in goes to the parent`() {
        assertFalse(move(dx = 1f, dy = 30f, roomY = false, roomX = true))
        assertFalse(move(dx = 30f, dy = 1f, roomX = false, roomY = true))
    }

    @Test
    fun `lifting the finger gives the gesture back`() {
        assertFalse(GraphTouch.disallowParent(GraphTouch.Phase.UP, true, true, true, true, 0f, 0f))
    }

    @Test
    fun `there is room on an axis when the content is larger than the view`() {
        assertTrue(GraphTouch.room(contentPx = 900f, viewPx = 600f))
        assertFalse(GraphTouch.room(contentPx = 500f, viewPx = 600f))
    }
}
