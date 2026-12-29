package io.yamsergey.dta.sidecar.ui.layout

/**
 * The sidecar's own end to a capture it asked for (bridge contract: a stated failure in the end). The bridge gives up after
 * 10 s, but it runs in the app's process: an app that is frozen says nothing. So the sidecar waits a little longer itself.
 * [schedule] and [failed] run on the screen's thread.
 */
class CaptureWait(
    private val appName: String,
    private val schedule: (delayMs: Long, task: Runnable) -> AutoCloseable,
    private val failed: (String) -> Unit,
) {
    private var timer: AutoCloseable? = null
    private var asked = 0

    fun begin() {
        answered()
        val mine = ++asked
        timer = schedule(TIMEOUT_MS, Runnable {
            if (mine != asked) return@Runnable
            timer = null
            failed("$appName did not answer within ${TIMEOUT_MS / 1000} s, so nothing was captured. It may be stalled: a debugger breakpoint, a blocked or suspended process.")
        })
    }

    /** The capture, or why there is none, has arrived. */
    fun answered() {
        asked++
        timer?.close()
        timer = null
    }

    private companion object {
        /** After the bridge's 10 s, so its own words win when it can say them. */
        const val TIMEOUT_MS = 12_000L
    }
}
