package io.yamsergey.dta.daemon.layout

import io.yamsergey.dta.daemon.adb.AdbExec

/**
 * Determines the foreground package from `dumpsys window`. Pure parser +
 * thin AdbExec adapter (constitution IV).
 */
class ForegroundDetector(private val runAdb: (List<String>) -> AdbExec.Result) {

    fun foregroundPackage(serial: String): String? = parseForegroundPackage(windows(serial))

    /** The foreground package, and whether what is in front is its DTA screen (081) rather than the app's own. */
    fun foreground(serial: String): Pair<String?, Boolean> = windows(serial).let { parseForegroundPackage(it) to parseSidecarInFront(it) }

    /** 081 (D-426): whether [pkg] is the app that answers the home key on [serial]. */
    fun isHome(serial: String, pkg: String): Boolean = homes.getOrPut(serial) {
        runAdb(listOf("-s", serial, "shell", "cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME"))
            .stdout.lineSequence().lastOrNull { '/' in it }?.substringBefore('/')?.trim().orEmpty()
    } == pkg

    /** The home app of each device, asked once: it changes only when the person picks another launcher. */
    private val homes = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun windows(serial: String): String = runAdb(listOf("-s", serial, "shell", "dumpsys", "window")).stdout

    companion object {
        private val FOCUS = Regex("""mCurrentFocus=Window\{[^}]*\s([A-Za-z0-9._]+)/[A-Za-z0-9._]+}""")
        private val FOCUSED_APP = Regex("""mFocusedApp=.*\s([A-Za-z0-9._]+)/[A-Za-z0-9._.]+""")

        private val SIDECAR = Regex("""mCurrentFocus=Window\{[^}]*/io\.yamsergey\.dta\.sidecar\.""")

        fun parseSidecarInFront(dumpsys: String): Boolean = SIDECAR.containsMatchIn(dumpsys)

        fun parseForegroundPackage(dumpsys: String): String? {
            FOCUS.find(dumpsys)?.let { return it.groupValues[1] }
            FOCUSED_APP.find(dumpsys)?.let { return it.groupValues[1] }
            return null
        }
    }
}
