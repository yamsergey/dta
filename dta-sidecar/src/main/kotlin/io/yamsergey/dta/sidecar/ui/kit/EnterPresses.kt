package io.yamsergey.dta.sidecar.ui.kit

/**
 * Which key events of Enter are a press of its own. A hardware key is handled by the keyboard app before the window, and
 * that can keep the press back or hand it over after the release: a field then gets a release alone (`TextView` acts on the
 * press only, and just moves the focus on) or the release first. Both halves of a press carry the time the key went down.
 */
class EnterPresses {
    private var last: Long? = null

    /** Whether the event of the press that began at [downTime] is the first of that press to arrive. */
    fun first(downTime: Long): Boolean = (downTime != last).also { last = downTime }
}
