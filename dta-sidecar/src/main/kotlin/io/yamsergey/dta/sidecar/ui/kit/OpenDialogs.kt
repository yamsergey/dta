package io.yamsergey.dta.sidecar.ui.kit

import android.app.Dialog

/** What was opened and may still be: [closeAll] closes those that are. Main thread only. */
class Opened<T>(private val isOpen: (T) -> Boolean, private val close: (T) -> Unit) {
    private val all = mutableListOf<T>()

    fun add(one: T) {
        all.removeAll { it != one && !isOpen(it) }
        all += one
    }

    fun closeAll() {
        val open = all.filter(isOpen)
        all.clear()
        open.forEach(close)
    }
}

/** The sheets and questions over the screen: a shortcut or a notification action closes them. */
object OpenDialogs {
    private val dialogs = Opened<Dialog>({ it.isShowing }, { it.dismiss() })

    fun add(dialog: Dialog) = dialogs.add(dialog)

    fun closeAll() = dialogs.closeAll()
}
