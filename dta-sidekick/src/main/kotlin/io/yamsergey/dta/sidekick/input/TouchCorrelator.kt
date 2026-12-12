package io.yamsergey.dta.sidekick.input

/**
 * 077 R7 (T019): ties a finger lift to the click handler that took it, or records it as a touch without a recorded handler.
 * A click recorded within [CLICK_WINDOW_MS] after the lift, in the same window, consumes it. A lift nothing consumed becomes
 * a touch [DELAY_MS] after it, unless it belongs to a scroll (a drag, or a touch that stops a fling, 064). A lift on a secure
 * window is only counted. Pure and single-threaded (the main thread): times and the scheduler are given.
 */
class TouchCorrelator(
    /** Runs the task once, [delayMs] later, on the thread that calls the other functions. */
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
    /** Whether a scroll was going on between the touch's down and its up (a drag ending, or a fling that the touch stopped). */
    private val scrolling: (downMono: Long, upMono: Long) -> Boolean,
    private val emit: (Touch) -> Unit,
) {
    /** A touch to record: where the finger lifted (screen pixels) and when. */
    data class Touch(val window: String, val x: Int, val y: Int, val mono: Long, val wallMs: Long)

    private class Pending(val window: String?, val x: Int, val y: Int, val downMono: Long, val upMono: Long, val wallMs: Long)

    private val pending = ArrayList<Pending>()

    /** Lifts on secure windows, counted and never located. */
    @Volatile
    var touchesSecure = 0
        private set

    /** A finger lifted at ([x], [y]) in [window] (null: not known), after going down at [downMono]; [upMono] and [wallMs] are the lift's. */
    fun up(window: String?, x: Int, y: Int, downMono: Long, upMono: Long, wallMs: Long, secure: Boolean) {
        if (secure) {
            touchesSecure++
            return
        }
        val p = Pending(window, x, y, downMono, upMono, wallMs)
        pending += p
        schedule(DELAY_MS) { fire(p) }
    }

    /** A click was recorded in [window] (null: not known) at [mono]: it takes the newest lift before it that it can belong to. */
    fun clicked(window: String?, mono: Long) {
        val p = pending.lastOrNull { (window == null || it.window == null || it.window == window) && mono >= it.upMono && mono - it.upMono <= CLICK_WINDOW_MS } ?: return
        pending.remove(p)
    }

    private fun fire(p: Pending) {
        if (!pending.remove(p)) return
        if (scrolling(p.downMono, p.upMono)) return
        emit(Touch(p.window ?: UNKNOWN_WINDOW, p.x, p.y, p.upMono, p.wallMs))
    }

    companion object {
        const val CLICK_WINDOW_MS = 100L
        const val DELAY_MS = 150L
        const val UNKNOWN_WINDOW = "unknown"

        /** The input source status's detail line about touches. */
        fun statusDetail(touchesSecure: Int): String =
            "touches no hooked handler took are recorded" + if (touchesSecure > 0) "; $touchesSecure on protected windows only counted" else ""
    }
}
