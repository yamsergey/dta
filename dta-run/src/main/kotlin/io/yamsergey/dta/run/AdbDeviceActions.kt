package io.yamsergey.dta.run

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The device commands of a run (research R4) through the daemon's adb ([adb] resolves it):
 * the app's launcher activity, `am start -W -S`, and the app's pid.
 */
class AdbDeviceActions(private val adb: suspend () -> String) : DeviceActions {

    override suspend fun resolveLauncher(serial: String, applicationId: String): String? = parseLauncher(launchers(serial, applicationId))

    override suspend fun sidecarIcon(serial: String, applicationId: String): Boolean? = parseSidecarIcon(launchers(serial, applicationId))

    /** Every launcher entry, not resolve-activity: with two of them (the app's and the sidecar's icon) that names the system's chooser. */
    private suspend fun launchers(serial: String, applicationId: String): String =
        shell(serial, "cmd", "package", "query-activities", "--brief", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", applicationId).output

    override suspend fun start(serial: String, component: String): LaunchOutcome {
        val result = shell(serial, "am", "start", "-W", "-S", "--user", "current", "-n", component)
        return parseStart(result.output, result.exit)
    }

    override suspend fun pidOf(serial: String, applicationId: String): Long? = parsePid(shell(serial, "pidof", applicationId).output)

    override suspend fun apiLevel(serial: String): Int? = parseApi(shell(serial, "getprop", "ro.build.version.sdk").output)

    private data class Result(val exit: Int, val output: String)

    private suspend fun shell(serial: String, vararg command: String): Result = withContext(Dispatchers.IO) {
        val process = ProcessBuilder(listOf(adb(), "-s", serial, "shell") + command).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = thread(isDaemon = true) { process.inputStream.bufferedReader().forEachLine { output.appendLine(it) } }
        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return@withContext Result(-1, "adb did not answer within $TIMEOUT_SECONDS s: ${command.joinToString(" ")}")
        }
        reader.join(1_000)
        Result(process.exitValue(), output.toString())
    }

    companion object {
        private const val TIMEOUT_SECONDS = 60L

        /** DTA's sidecar (feature 081) adds a launcher icon of its own to the app: it is never the app that is started. */
        private const val SIDECAR_PACKAGE = "io.yamsergey.dta.sidecar."

        /** `query-activities --brief` prints a `package/.Activity` line per entry; the app's first one that is not the sidecar's. */
        fun parseLauncher(output: String): String? = entries(output).firstOrNull { !it.substringAfter('/').startsWith(SIDECAR_PACKAGE) }

        /** Null when the listing names no launcher entry at all: it then says nothing about the icon. */
        fun parseSidecarIcon(output: String): Boolean? =
            entries(output).takeIf { it.isNotEmpty() }?.any { it.substringAfter('/').startsWith(SIDECAR_PACKAGE) }

        private fun entries(output: String) = output.lines().map { it.trim() }.filter { '/' in it && ' ' !in it }

        /** `am start -W` reports `Error: …` (or `Error type N` alone) when the activity did not start. */
        fun parseStart(output: String, exit: Int): LaunchOutcome {
            val lines = output.lines().map { it.trim() }
            lines.firstOrNull { it.startsWith("Error:") }?.let { return LaunchOutcome.Failed(it.removePrefix("Error:").trim()) }
            lines.firstOrNull { it.startsWith("Error type") }?.let { return LaunchOutcome.Failed(it) }
            if (exit != 0) return LaunchOutcome.Failed(lines.lastOrNull { it.isNotEmpty() } ?: "am start exited with $exit")
            return LaunchOutcome.Started(restarted = false)
        }

        /** `getprop ro.build.version.sdk` prints the number alone; anything else is not known. */
        fun parseApi(output: String): Int? = output.trim().toIntOrNull()

        /** `pidof` prints nothing when the app does not run; several pids (several processes) give the first. */
        fun parsePid(output: String): Long? = output.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull()
    }
}
