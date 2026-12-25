package io.yamsergey.dta.sidecar.ui.json

/**
 * Who owns a touch gesture when the JSON graph sits inside a page that scrolls (found on a phone: a vertical swipe moved the page, not the graph). The
 * graph claims the gesture on touch down and keeps it while it pans, pinches, or has room to pan in the swipe's direction; a swipe it has no room
 * for goes to the page. Pure, so it is tested without a device.
 */
object GraphTouch {
    enum class Phase { DOWN, MOVE, UP }

    fun disallowParent(phase: Phase, scaling: Boolean, panning: Boolean, roomX: Boolean, roomY: Boolean, dx: Float, dy: Float): Boolean = when (phase) {
        Phase.DOWN -> true
        Phase.UP -> false
        Phase.MOVE -> scaling || panning || if (Math.abs(dx) >= Math.abs(dy)) roomX else roomY
    }

    /** Room to pan along an axis: the (zoomed) content is larger than the view. */
    fun room(contentPx: Float, viewPx: Float): Boolean = contentPx > viewPx
}
