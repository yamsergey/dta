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
}
