package io.yamsergey.dta.sidecar.ui.kit

import android.app.Dialog
import android.content.Context

/** What was opened and may still be: [closeAll] closes those that are. Main thread only. */
class Opened<T>(private val isOpen: (T) -> Boolean, private val close: (T) -> Unit) {
    private val all = mutableListOf<T>()

    fun add(one: T) {
        all.removeAll { it != one && !isOpen(it) }
        all += one
    }

    /** Closes the open ones [again] knows how to open anew, and gives what opens them, in the order they were opened. */
    fun <R : Any> take(again: (T) -> R?): List<R> {
        val taken = all.filter(isOpen).mapNotNull { one -> again(one)?.let { one to it } }
        taken.forEach { (one, _) -> all.remove(one); close(one) }
        return taken.map { it.second }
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

    private var pending: List<(Context) -> Unit> = emptyList()

    /**
     * The screen is about to be built again (day and night, another size): the sheets that hold all they show
     * ([SheetDialog.again]) are closed, to be opened anew by [openAgain]. The others are their screens' to keep.
     */
    fun stash() { pending = dialogs.take { (it as? SheetDialog)?.again } }

    /** Opens what [stash] closed, over the screen built again. */
    fun openAgain(context: Context) {
        val opening = pending
        pending = emptyList()
        opening.forEach { it(context) }
    }
}
