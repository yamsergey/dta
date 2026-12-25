package io.yamsergey.dta.sidecar

import android.content.Context
import java.io.File

/**
 * The crash guard of the sidecar's own process (`:dta`): an uncaught exception is written to the sidecar's files before the process goes on
 * dying as it would have. Installed only in that process, so the app's own process and its handler are never touched.
 */
object CrashLog {
    fun isSidecarProcess(name: String?): Boolean = name != null && name.endsWith(":dta")

    fun store(context: Context) = CrashStore(File(context.filesDir, "dta-sidecar/crashes"))

    private fun processName(): String? = runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000').trim() }.getOrNull()

    @Volatile private var installed = false

    fun install(context: Context) {
        if (installed || !isSidecarProcess(processName())) return
        installed = true
        val crashes = store(context.applicationContext)
        val prior = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            crashes.record(thread.name, error)
            prior?.uncaughtException(thread, error)
        }
    }
}
