package io.yamsergey.dta.sidecar.ui.network

/**
 * Keeps a list still under a finger: a ListView whose data changes between the press and the click drops the click (and
 * the row under the finger is another one). Ask [admit] before drawing; what it refused is drawn after [up], once the
 * click, which runs a moment later, is done. All on one thread.
 */
class TouchHold(
    private val releaseMs: Long,
    /** Runs the task on the same thread after the delay. */
    private val post: (delayMs: Long, task: () -> Unit) -> Unit,
    private val redraw: () -> Unit,
) {
    private var held = false
    private var missed = false
    private var press = 0

    fun down() { held = true; press++ }

    fun up() {
        val mine = press
        post(releaseMs) {
            if (mine != press) return@post
            held = false
            if (missed) { missed = false; redraw() }
        }
    }

    fun admit(): Boolean = !held.also { if (it) missed = true }
}
