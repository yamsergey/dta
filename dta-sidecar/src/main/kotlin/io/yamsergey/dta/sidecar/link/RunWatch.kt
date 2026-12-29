package io.yamsergey.dta.sidecar.link

/**
 * Says when the app began a new run while the sidecar was open (feature 081, edge case): a run is the main process's id.
 * A restart under a living sidecar is seen in memory. A reinstall kills the sidecar with the app, so the run shown is
 * also marked in a file while a screen is visible ([write]) and cleared when the screen leaves; a mark that is still
 * there at the next start is a sidecar that was open when its process died.
 */
class RunWatch(private val read: () -> Int?, private val write: (Int?) -> Unit) {
    private var last: Int? = null
    private var visible = false

    /** True from the first answer of another run until the line is dismissed or the sidecar leaves the screen. */
    var changed = false
        private set

    fun onStart() {
        visible = true
        last?.let(write)
    }

    fun onRunning(pid: Int) {
        val before = last ?: read()
        if (before != null && before != pid) changed = true
        last = pid
        if (visible) write(pid)
    }

    /** The person has read the line: it goes until another new run. */
    fun dismiss() {
        changed = false
    }

    fun onStop() {
        visible = false
        changed = false
        write(null)
    }
}
