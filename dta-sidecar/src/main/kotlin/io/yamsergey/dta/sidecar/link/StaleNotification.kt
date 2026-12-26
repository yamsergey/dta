package io.yamsergey.dta.sidecar.link

/**
 * The notification counts what the app's process records, and a killed process cannot take it down: the sidecar does,
 * when it sees the app's process gone ([mainPid] is null, or still the [dead] one the system has not yet dropped).
 */
class StaleNotification(private val mainPid: () -> Int?, private val cancel: () -> Unit) {
    fun appGone(dead: Int? = null) {
        val pid = mainPid()
        if (pid == null || pid == dead) cancel()
    }
}
