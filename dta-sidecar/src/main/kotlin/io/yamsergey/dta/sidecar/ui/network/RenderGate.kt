package io.yamsergey.dta.sidecar.ui.network

/**
 * Draws a changing list at most once per [gapMs]: [request] may come from any thread as often as it likes; one draw waits at a time and runs
 * [gapMs] after the last one. A socket writing ten messages a second made the main thread rebuild the chips and the list per record.
 */
class RenderGate(
    private val gapMs: Long,
    private val clock: () -> Long,
    /** Runs the task on the drawing thread after the delay. */
    private val post: (delayMs: Long, task: () -> Unit) -> Unit,
    private val draw: () -> Unit,
) {
    private var queued = false
    private var last = Long.MIN_VALUE / 2

    fun request() {
        val wait: Long
        synchronized(this) {
            if (queued) return
            queued = true
            wait = (gapMs - (clock() - last)).coerceIn(0, gapMs)
        }
        post(wait) {
            synchronized(this) { queued = false; last = clock() }
            draw()
        }
    }
}
