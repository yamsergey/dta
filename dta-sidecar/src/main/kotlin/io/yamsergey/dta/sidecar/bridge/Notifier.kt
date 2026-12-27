package io.yamsergey.dta.sidecar.bridge

/**
 * What the notification says and when (feature 081, bridge contract), without Android: "N requests · M errors", the last
 * request, the actions Open, Capture screen and Rules. Shown only when the system lets the app notify and the setting is on;
 * updated at most every [MIN_GAP_MS]; never ongoing. The Android side posts what [post] is given.
 */
class Notifier(
    private val systemEnabled: () -> Boolean,
    private val settingOn: () -> Boolean,
    private val clock: () -> Long,
    private val post: (Content) -> Unit,
    private val cancel: () -> Unit,
) {
    enum class Action { OPEN, CAPTURE_SCREEN, RULES }

    class Last(val method: String, val target: String, val status: String, val ms: Long?)

    class State(val requests: Int, val errors: Int, val last: Last?)

    /** [captureId]: the capture "Open" shows (the Layout screen, a failed one with its reason) instead of Network. */
    class Content(val title: String, val text: String?, val actions: List<Action>, val ongoing: Boolean = false, val captureId: String? = null)

    private var shown = false
    private var lastPostAt = Long.MIN_VALUE / 2
    private var latest: State? = null
    private var heldUntil = Long.MIN_VALUE

    /** A newer state waits for its time. */
    @get:Synchronized val dirty: Boolean get() = pending

    private var pending = false

    @Synchronized
    fun update(state: State) {
        latest = state
        pending = true
        flush()
    }

    /** Posts the newest state if 2 s have passed since the last post (the bridge calls this on a timer, too). */
    @Synchronized
    fun flush() {
        val state = latest ?: return
        if (!pending) return
        if (!allowed()) { remove(); pending = false; return }
        if (clock() - lastPostAt < MIN_GAP_MS || clock() < heldUntil) return
        pending = false
        send(Content(title(state), state.last?.let(::line), listOf(Action.OPEN, Action.CAPTURE_SCREEN, Action.RULES)))
    }

    /** "Screen captured · Open": at once; the counts and the actions come back after [HOLD_MS], with or without traffic. */
    @Synchronized
    fun captured(captureId: String) {
        if (!allowed()) return
        heldUntil = clock() + HOLD_MS
        send(Content("Screen captured · Open", null, listOf(Action.OPEN), captureId = captureId))
        pending = true
    }

    /** The capture from the notification did not work: the reason, at once, held as "Screen captured" is. */
    @Synchronized
    fun failed(reason: String, captureId: String?) {
        if (!allowed()) return
        heldUntil = clock() + HOLD_MS
        send(Content("Screen not captured", reason, listOf(Action.OPEN), captureId = captureId))
        pending = true
    }

    /** The app's process ends or the notification was turned off. */
    @Synchronized
    fun clear() = remove()

    private fun allowed() = systemEnabled() && settingOn()

    private fun send(content: Content) {
        lastPostAt = clock()
        shown = true
        post(content)
    }

    private fun remove() {
        if (!shown) return
        shown = false
        cancel()
    }

    private fun title(s: State) = "${s.requests} ${if (s.requests == 1) "request" else "requests"} · ${s.errors} ${if (s.errors == 1) "error" else "errors"}"

    private fun line(l: Last) = "Last: ${l.method} ${l.target} · ${l.status}" + (l.ms?.let { " · $it ms" } ?: "")

    companion object {
        const val MIN_GAP_MS = 2_000L

        /** "Screen captured · Open" and "Screen not captured" stay this long before the counts come back. */
        const val HOLD_MS = 10_000L
    }
}
