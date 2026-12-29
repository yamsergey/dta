package io.yamsergey.dta.sidecar.ui.network

/**
 * A redraw that a read brings waits while a finger is on the page: rebuilding the rows under it took the button away
 * between the touch and its click, and the tap was lost (D-400). Those that wait run in the order they came; main thread only.
 */
class HeldRedraw {
    private var touching = false
    private var touches = 0
    private val waiting = ArrayList<() -> Unit>()

    fun down() { touching = true; touches++ }

    /** The finger is up: [post] runs after what the touch posted (the button's click). */
    fun up(post: (() -> Unit) -> Unit) {
        val at = touches
        post {
            if (touches == at) {
                touching = false
                waiting.toList().also { waiting.clear() }.forEach { it() }
            }
        }
    }

    /**
     * A touch event as the page's frame dispatches it: [down] starts a touch, [end] (up or cancel) ends it; [dispatch] is
     * the frame's own dispatch and says whether anything took the event.
     */
    fun touch(down: Boolean, end: Boolean, dispatch: () -> Boolean, post: (() -> Unit) -> Unit): Boolean {
        if (down) down()
        val handled = dispatch()
        // Nothing took the "down": no "up" follows it here, the touch is over.
        if (end || down && !handled) up(post)
        return handled
    }

    fun run(redraw: () -> Unit) {
        if (touching) waiting += redraw else redraw()
    }
}
