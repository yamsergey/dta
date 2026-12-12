package io.yamsergey.dta.sidekick.input

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import io.yamsergey.dta.shim.EntryHandler
import io.yamsergey.dta.sidekick.hooks.Hooks
import io.yamsergey.dta.sidekick.timeline.TimelineBuffer

/**
 * 077 R7 (T019): finger lifts no hooked click handler took. One ENTRY hook on `View#dispatchPointerEvent`, which the window's
 * root view receives for every pointer event; the handler returns at once unless the event is `ACTION_UP` (a read of the
 * action, nothing allocated by this code before it). The rest is in [TouchCorrelator]. Observes only (constitution I).
 * Never throws into the app.
 */
class TouchRecorder(
    private val buffer: TimelineBuffer,
    private val windowIdOf: (View) -> String? = { null },
    scrolling: (downMono: Long, upMono: Long) -> Boolean = { _, _ -> false },
) {
    private val main = Handler(Looper.getMainLooper())

    val correlator = TouchCorrelator(
        schedule = { delay, task -> main.postDelayed(task, delay) },
        scrolling = scrolling,
        emit = { touch -> buffer.append { id, seq -> InputEvents.touch(id, seq, touch.mono, touch.wallMs, touch) } },
    )

    /** The hook, to go in the same class reload as `View#performClick` (a second reload of View costs 290 ms). */
    fun spec(): Hooks.Spec = Hooks.Spec.entry(METHOD, DESCRIPTOR, EntryHandler { self, params -> pointer(self, params) })

    private fun pointer(self: Any?, params: Array<Any?>) {
        try {
            val event = params[0] as? MotionEvent ?: return
            if (event.actionMasked != MotionEvent.ACTION_UP) return
            val root = self as? View ?: return
            if (root.parent is View) return
            val secure = (root.layoutParams as? WindowManager.LayoutParams)?.let { (it.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0 } ?: false
            val wall = System.currentTimeMillis() - (SystemClock.uptimeMillis() - event.eventTime)
            val window = if (secure) null else runCatching { windowIdOf(root) }.getOrNull()
            correlator.up(window, event.rawX.toInt(), event.rawY.toInt(), event.downTime, event.eventTime, wall, secure)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val METHOD = "dispatchPointerEvent"
        const val DESCRIPTOR = "(Landroid/view/MotionEvent;)Z"
    }
}
