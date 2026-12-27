package io.yamsergey.dta.sidecar.ui.network

/**
 * Taps on "Earlier messages" and "Later messages": one read at a time, and a tap made during it waits and is taken when it
 * is over, so each moves the window (D-400). [take] does what a tap asks for against what is shown now; true when it
 * started a read, whose end [done] is told. Main thread only.
 */
class TapQueue(private val take: (later: Boolean) -> Boolean) {
    private var reading = false
    private val waiting = ArrayDeque<Boolean>()

    fun tap(later: Boolean) {
        if (reading) waiting.addLast(later) else reading = take(later)
    }

    /** The read is over and shown: what waited is taken in order, until one of them reads again. */
    fun done() {
        reading = false
        while (!reading && waiting.isNotEmpty()) reading = take(waiting.removeFirst())
    }

    /** The read failed and its page says so: what waited is not asked for. */
    fun clear() {
        reading = false
        waiting.clear()
    }
}
