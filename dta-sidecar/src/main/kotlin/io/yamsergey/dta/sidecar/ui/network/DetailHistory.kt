package io.yamsergey.dta.sidecar.ui.network

/**
 * What the detail pane showed before: a message's "Connection ›" pushes the connection, Back returns to the message, and Back again closes
 * the detail. Opening a row from the list starts over.
 */
class DetailHistory<T> {
    private val stack = ArrayList<T>()

    val current: T? get() = stack.lastOrNull()

    /** A row opened from the list: the history starts with it. */
    fun open(item: T) { stack.clear(); stack += item }

    /** A page opened from the one shown (a message's connection). */
    fun push(item: T) { stack += item }

    /** Drops the page shown; returns the one to show again, or null when the detail should close. */
    fun back(): T? {
        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
        return stack.lastOrNull()
    }

    /** Every page, the list's row first. */
    val all: List<T> get() = stack.toList()

    fun restore(pages: List<T>) { stack.clear(); stack += pages }

    fun clear() = stack.clear()
}
