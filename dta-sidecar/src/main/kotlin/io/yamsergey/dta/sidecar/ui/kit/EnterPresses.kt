package io.yamsergey.dta.sidecar.ui.kit

import android.view.KeyEvent
import android.widget.EditText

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

/**
 * What Enter does in a field, the only way a field takes it: the keyboard's own button comes as an editor action, a hardware
 * Enter is taken from the key on whichever half of the press arrives. [presses] outlives a field built anew.
 */
fun EditText.onEnter(presses: EnterPresses, act: () -> Unit) {
    setOnKeyListener { _, code, event ->
        val enter = code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (enter && !event.isCanceled && presses.first(event.downTime)) act()
        enter
    }
    setOnEditorActionListener { _, _, _ -> act(); true }
}
