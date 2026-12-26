package io.yamsergey.dta.sidecar.bridge

/** What one capture read: the `LayoutCapture` as JSON, the picture, the screen it was taken on; or why it could not be taken. */
class Captured(val treeJson: String?, val png: ByteArray?, val activity: String?, val error: String?)

/** The answer of a capture asked for now. */
class CaptureNowResult(val id: String?, val error: String?)

/**
 * What stood between the person and the app's screen when a capture was asked for: [absent] when the app's screen was not in
 * front at all (nothing to capture), [over] when something of the system was over it (captured, without that).
 */
data class Front(val absent: String?, val over: String?)

/**
 * Says what the app itself can tell: the screen, the lock screen, and whether an activity of it is [visible] or [covered].
 * Which other app is in front Android does not tell an app without the usage-access permission, which is never asked for.
 */
fun front(app: String, screenOn: Boolean, locked: Boolean, visible: Boolean, covered: Boolean): Front = when {
    visible && !covered -> Front(null, null) // resumed, also when shown over the lock screen
    !screenOn -> Front("The screen was off, so $app's screen was not captured.", null)
    locked -> Front("The lock screen was in front, so $app's screen was not captured. Unlock the phone, then Capture.", null)
    !visible -> Front("Another app or the home screen was in front, not $app, so its screen was not captured. Android does not tell an app which one. Open $app, then Capture.", null)
    else -> Front(null, "A system dialog (a permission request, for instance) was over $app: it is not in the picture or the tree.")
}

/**
 * The capture flow of the bridge (feature 081, bridge contract), in the app's own process. "Capture" from the sidecar asks
 * [captureWhenShown]; the sidecar opens the app, and when an activity of the app has drawn a frame ([onActivityShown]) the
 * screen is captured once, stored, and the sidecar is started with the capture's id (the app is in front, so the start is
 * allowed). Nothing shown within [timeoutMs]: a stated failure is stored and the sidecar started just the same. Ports
 * ([capturer], [schedule], [work]) are injected so the flow is tested without a device.
 */
class CaptureCoordinator(
    private val capturer: () -> Captured,
    private val store: CaptureStore,
    private val start: (captureId: String) -> Unit,
    private val schedule: (delayMs: Long, task: Runnable) -> AutoCloseable,
    private val clock: () -> Long,
    private val work: (Runnable) -> Unit,
    private val timeoutMs: Long = 10_000,
    /** Why an app that is on top cannot be shown (a system dialog over it); null when it is simply not there. */
    private val blocked: () -> String? = { null },
    /** What is in front right now; asked when a capture is taken of what is shown. */
    private val front: () -> Front = { Front(null, null) },
) {
    private val lock = Any()
    private var pending: AutoCloseable? = null
    private var waiting = false

    /** True: pending (a second ask while one waits is the same one). */
    fun captureWhenShown(): Boolean {
        synchronized(lock) {
            if (waiting) return true
            waiting = true
            pending = schedule(timeoutMs, Runnable { timedOut() })
        }
        return true
    }

    /** An activity of the app is resumed and has drawn: capture if one is waiting. */
    fun onActivityShown(activity: String) {
        synchronized(lock) {
            if (!waiting) return
            waiting = false
            pending?.close()
            pending = null
        }
        work(Runnable { captureAndStart() })
    }

    private fun captureAndStart() {
        val c = try { capturer() } catch (e: Exception) { Captured(null, null, null, "The capture failed: ${e.message ?: e.javaClass.simpleName}") }
        val id = store.save(clock(), c.activity, c.treeJson, c.png, c.error)
        start(id)
    }

    private fun timedOut() {
        synchronized(lock) {
            if (!waiting) return
            waiting = false
            pending = null
        }
        val why = front().absent ?: blocked() ?: "The app did not come on screen within ${timeoutMs / 1000} s, so nothing was captured."
        val id = store.save(clock(), null, null, null, why)
        start(id)
    }

    /**
     * Capture what is shown now (the notification action): the id, or why not. With another screen in front the reason is
     * stored, so Layout states it; a capture that failed otherwise stores nothing.
     */
    fun captureNow(): CaptureNowResult {
        val seen = front()
        seen.absent?.let { return CaptureNowResult(store.save(clock(), null, null, null, it), it) }
        val c = try { capturer() } catch (e: Exception) { Captured(null, null, null, "The capture failed: ${e.message ?: e.javaClass.simpleName}") }
        if (c.error != null && c.treeJson == null) return CaptureNowResult(null, c.error)
        return CaptureNowResult(store.save(clock(), c.activity, c.treeJson, c.png, c.error, seen.over), null)
    }
}

/** The app's activities as its lifecycle callbacks tell them: [covered] when one is visible and none has the focus of a resumed one. */
class ActivitiesSeen<A : Any> {
    // Told on the main thread, read by the capture's thread too.
    private val visible: MutableSet<A> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val front: MutableSet<A> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun started(a: A) { visible += a }
    fun resumed(a: A) { front += a }
    fun paused(a: A) { front -= a }
    fun stopped(a: A) { visible -= a; front -= a }
    fun visible(): Boolean = visible.isNotEmpty()
    fun covered(): Boolean = visible.isNotEmpty() && front.isEmpty()
}
