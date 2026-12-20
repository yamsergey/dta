package io.yamsergey.dta.present.layout

/**
 * Feature 057 (US2): when the Layout view takes its next capture, and the line that says why.
 * Auto follows the app's screen-change signal: one capture after [DEBOUNCE_MS] of quiet, at
 * least [gapMs] apart (doubled up to [MAX_GAP_MS] while captures are slow on the app's main
 * thread), [STEADY_GAP_MS] apart while the screen never settles; one capture at a time; only
 * while shown. Manual never captures by itself; it says when the screen changed after the shown
 * capture. Pure: the caller tells it what happened and asks [due].
 */
class RefreshPolicy {
    enum class Mode { AUTO, MANUAL }

    /** [PAUSED] (079): Android froze the app in the background; nothing is captured until it is opened again. */
    enum class Signal { WAITING, WATCHING, UNSUPPORTED, RECONNECTING, NO_DTA, PAUSED }

    /** D-283: choosing Auto starts a new run: the slow back-off begins again at [MIN_GAP_MS], whatever slow captures came by hand. */
    var mode = Mode.MANUAL
        set(value) {
            if (value == Mode.AUTO && field != Mode.AUTO) gapMs = MIN_GAP_MS
            field = value
        }
    var shown = false
    /** A window that is not the app's is in front: Auto waits for the app (US4). */
    var inFront: String? = null
    var signal = Signal.WAITING

    private var inFlight = false
    private var capturedAt: Long? = null
    private var startedAt = Long.MIN_VALUE / 2
    private var firstChange: Long? = null
    private var lastChange: Long? = null
    /** D-191: a run of signals with no pause of [QUIET_MS]; captures do not end it (they only reset first/lastChange). */
    private var burstStart: Long? = null
    private var lastSignal: Long? = null
    private var reasons = linkedSetOf<String>()
    private var lastMainMs: Long? = null
    private var failedAt: Long = Long.MIN_VALUE / 2

    /** What the pending change signals say (windows, layout, compose, "during the capture"…): why the next Auto capture is due. */
    val pendingReasons: List<String> get() = reasons.toList()

    /** The current minimum time between captures. */
    var gapMs = MIN_GAP_MS
        private set

    /** Another device or app: nothing of the old one counts. */
    fun reset() {
        inFlight = false; retryAfterFailure = false; capturedAt = null; lookedAt = null; recorded.clear(); startedAt = Long.MIN_VALUE / 2
        firstChange = null; lastChange = null; burstStart = null; lastSignal = null; reasons.clear(); lastMainMs = null
        gapMs = MIN_GAP_MS; signal = Signal.WAITING; failedAt = Long.MIN_VALUE / 2
    }

    /** D-307: a change signal that counts, with the device's own stamp of it (when it has one). */
    private class Pending(val arrival: Long, val deviceAt: Long?, val why: List<String>)
    private val recorded = ArrayList<Pending>()
    /** D-307: the device's own time of the last capture's last look at the screen; null when it gave none (uiautomator, an older app). */
    private var lookedAt: Long? = null

    /**
     * A change signal reached this computer at [at]; [deviceAt] is the device's own stamp of it (the same clock as a capture answer's
     * `lookedAtMs`, so the two compare whatever the host's clock says). A signal stamped at or before the shown capture's last look is covered
     * by it, and one stamped after is a new change, whichever reached this computer first (057 SC-002). Where either side has no device time
     * the arrival decides: a signal that came before the answer is covered.
     */
    fun changed(at: Long, why: List<String>, deviceAt: Long? = null) {
        val looked = lookedAt
        val covered = if (deviceAt != null && looked != null) deviceAt <= looked else capturedAt != null && at < capturedAt!!
        if (covered) return
        recorded += Pending(at, deviceAt, why)
        record(at, why)
    }

    private fun record(at: Long, why: List<String>) {
        if (firstChange == null) firstChange = at
        lastChange = at
        if (lastSignal == null || at - lastSignal!! > QUIET_MS) burstStart = at
        lastSignal = at
        reasons += why
    }

    fun captureStarted(at: Long) { inFlight = true; startedAt = at; retryAfterFailure = false }

    /** [looked]: the device's own time of the capture's last look at the screen. What came while it ran and was stamped after it is still a change. */
    fun captureDone(at: Long, mainThreadMs: Long?, looked: Long? = null) {
        inFlight = false
        capturedAt = at
        lookedAt = looked
        val keep = if (looked != null) recorded.filter { it.deviceAt != null && it.deviceAt > looked } else emptyList()
        recorded.clear()
        firstChange = null
        lastChange = null
        reasons.clear()
        keep.forEach { recorded += it; if (firstChange == null) firstChange = it.arrival; lastChange = it.arrival; reasons += it.why }
        lastMainMs = mainThreadMs
        gapMs = if (mainThreadMs != null && mainThreadMs > SLOW_MS) (gapMs * 2).coerceAtMost(MAX_GAP_MS) else MIN_GAP_MS
    }

    /** [at]: when the failed capture ended; the gap runs from there (057 decision 1: the last capture includes a failed one, D-198). [slow]: the app did not answer in time; the gap doubles (up to [MAX_GAP_MS]) and Auto tries again then. */
    fun captureFailed(at: Long, slow: Boolean = false) {
        inFlight = false
        failedAt = at
        if (slow) gapMs = (gapMs * 2).coerceAtMost(MAX_GAP_MS)
        // Auto goes on: the failed capture is tried again after the gap, though no change is pending (the main thread was blocked, so none came).
        retryAfterFailure = slow
    }

    /** A capture failed in a way that may pass (a timeout, an error of the daemon): Auto owes one more after the gap. Ended by the next capture. */
    private var retryAfterFailure = false

    /**
     * The next Auto capture is that retry: no change is pending. Not while the app cannot be reached or followed (its error would blink every
     * [MAX_GAP_MS]); reaching it again is a change of its own (D-155).
     */
    val retryDue: Boolean get() = retryAfterFailure && firstChange == null && (signal == Signal.WATCHING || signal == Signal.WAITING)

    /** The screen keeps changing: signals have come without a pause for [STEADY_MS] (also across captures, D-191). */
    fun keepsChanging(now: Long): Boolean {
        val first = burstStart ?: return false
        val last = lastSignal ?: return false
        return now - first >= STEADY_MS && now - last < QUIET_MS
    }

    /** When to capture next (epoch ms), or null when nothing is due. */
    fun due(now: Long): Long? {
        if (mode != Mode.AUTO || !shown || inFlight || inFront != null || signal == Signal.PAUSED) return null
        if (retryDue) return failedAt + gapMs
        val first = firstChange ?: return null
        val last = lastChange ?: return null
        val gap = if (keepsChanging(now)) maxOf(gapMs, STEADY_GAP_MS) else gapMs
        val settled = minOf(last + DEBOUNCE_MS, first + STEADY_MS)
        // D-191: the gap runs from the end of the last capture, so two captures are never closer than it by the app's clock.
        return maxOf(settled, maxOf(startedAt, capturedAt ?: Long.MIN_VALUE / 2, failedAt) + gap)
    }

    /** The line under the Refresh choice, and whether it is a caveat. */
    fun line(now: Long): Pair<String, Boolean> {
        val cost = "Each capture briefly runs on the app's main thread."
        val cannot = when (signal) {
            Signal.NO_DTA -> "it has no DTA inside, so it reports no screen changes"
            Signal.UNSUPPORTED -> "its DTA is older and reports no screen changes"
            else -> null
        }
        val changedSince = firstChange?.let { f -> capturedAt?.let { c -> "The screen changed ${((f - c) / 1000).coerceAtLeast(0)} s after this capture (${reasons.joinToString(", ")})." } }
        if (signal == Signal.PAUSED) {
            return (if (mode == Mode.AUTO) "Auto is stopped while the app is paused by Android in the background; it follows the app again when you open it."
            else "The app is paused by Android in the background; Refresh works again when you open it.") to true
        }
        return when (mode) {
            Mode.MANUAL -> if (changedSince != null) "$changedSince Refresh to see it. Manual, because each capture briefly runs on the app's main thread." to true
            else "Refresh by hand. $cost" to false
            Mode.AUTO -> when {
                cannot != null -> "Auto cannot follow this app: $cannot. Refresh to update." to true
                inFront != null -> "Paused while $inFront is in front of the app; refreshes when the app is back." to true
                signal == Signal.RECONNECTING -> "Auto is waiting for the app to be reachable again." to true
                keepsChanging(now) -> "The screen keeps changing: Auto refreshes every ${maxOf(gapMs, STEADY_GAP_MS) / 1000} s. Choose Manual to stop it." to true
                // D-197: a main-thread time is named only when it is over the threshold (a capture that timed out has none to name).
                gapMs > MIN_GAP_MS -> {
                    val ms = lastMainMs?.takeIf { it > SLOW_MS }
                    (if (ms != null) "Captures are slow ($ms ms on the app's main thread): Auto waits ${gapMs / 1000.0} s between them."
                    else "The last capture did not finish in time: Auto waits ${gapMs / 1000.0} s between captures.") to true
                }
                else -> "Follows the app: refreshes after the screen changes (windows, layout, Compose state), at most once a second, while this tab is shown. $cost" to false
            }
        }
    }

    companion object {
        const val DEBOUNCE_MS = 500L
        /** The app sends at most two signals a second: a longer pause ends a run of changes. */
        const val QUIET_MS = 1_000L
        const val MIN_GAP_MS = 1_000L
        const val MAX_GAP_MS = 8_000L
        const val SLOW_MS = 100L
        const val STEADY_MS = 3_000L
        const val STEADY_GAP_MS = 3_000L
    }
}
