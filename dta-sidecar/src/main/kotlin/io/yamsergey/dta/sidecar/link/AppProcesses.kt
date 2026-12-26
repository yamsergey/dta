package io.yamsergey.dta.sidecar.link

import android.app.ActivityManager
import android.content.Context
import java.io.File

/** The names of the app's running processes: the main process is named like the package. */
fun interface ProcessList {
    fun running(): Set<String>

    /** Whether Android has frozen this process: it answers nothing until it is thawed. */
    fun frozen(processName: String): Boolean = false
}

/** Where a frozen process's main thread waits, as `/proc/<pid>/wchan` names it: the cgroup freezer, or the older one. */
internal fun frozenWaitChannel(wchan: String): Boolean = wchan.trim().let { it == "do_freezer_trap" || it == "__refrigerator" }

/** Whether `/proc/<pid>/stat` says the process has ended (a zombie, or dead): its state follows the name in brackets. */
internal fun deadStat(stat: String): Boolean = stat.substringAfterLast(')').trimStart().firstOrNull().let { it == 'Z' || it == 'X' || it == 'x' }

/**
 * [ActivityManager.getRunningAppProcesses] answers the caller's own app only (Android 5.1 and later), which is
 * what the sidecar needs: is the main process there, besides its own `:dta`.
 */
class AppProcesses(private val context: Context) : ProcessList {
    override fun running(): Set<String> {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptySet()
        // The system lists a killed process for some seconds more: `/proc` knows at once.
        return manager.runningAppProcesses.orEmpty().filter { alive(it.pid) }.map { it.processName }.toSet()
    }

    private fun alive(pid: Int): Boolean =
        File("/proc/$pid").exists() && runCatching { !deadStat(File("/proc/$pid/stat").readText()) }.getOrDefault(true)

    /** Read from `/proc`, which the app's own user may; false when it cannot be read. */
    override fun frozen(processName: String): Boolean {
        val pid = pidOf(processName) ?: return false
        return runCatching { frozenWaitChannel(File("/proc/$pid/wchan").readText()) }.getOrDefault(false)
    }

    /** The id of the app's process of this name; null when it is not running. */
    fun pidOf(processName: String): Int? {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        return manager.runningAppProcesses.orEmpty().firstOrNull { it.processName == processName }?.pid
    }
}
