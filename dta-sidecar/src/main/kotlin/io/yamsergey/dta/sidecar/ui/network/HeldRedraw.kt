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

    fun run(redraw: () -> Unit) {
        if (touching) waiting += redraw else redraw()
    }
}
