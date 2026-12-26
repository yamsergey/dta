package io.yamsergey.dta.sidecar.link

import android.app.ActivityManager
import android.content.Context

/** The names of the app's running processes: the main process is named like the package. */
fun interface ProcessList {
    fun running(): Set<String>
}

/**
 * [ActivityManager.getRunningAppProcesses] answers the caller's own app only (Android 5.1 and later), which is
 * what the sidecar needs: is the main process there, besides its own `:dta`.
 */
class AppProcesses(private val context: Context) : ProcessList {
    override fun running(): Set<String> {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptySet()
        return manager.runningAppProcesses.orEmpty().map { it.processName }.toSet()
    }

    /** The id of the app's process of this name; null when it is not running. */
    fun pidOf(processName: String): Int? {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        return manager.runningAppProcesses.orEmpty().firstOrNull { it.processName == processName }?.pid
    }
}
