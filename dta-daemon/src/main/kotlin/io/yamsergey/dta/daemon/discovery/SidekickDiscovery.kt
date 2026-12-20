package io.yamsergey.dta.daemon.discovery

import io.yamsergey.dta.daemon.adb.AdbExec

data class Device(val serial: String, val state: State) {
    enum class State { ONLINE, OFFLINE, UNAUTHORIZED }
}

data class SidekickInstance(
    val serial: String,
    val packageName: String,
    /** D-074: the socket's inode in /proc/net/unix; a new one is a new process of the app. */
    val socket: String? = null,
    /** 079: Android froze the process (cached in the background); its socket stays but it answers nothing until it thaws. */
    val paused: Boolean = false,
)

/** THE identity currency for (device, app) across all daemon components. */
data class ConnectionKey(val serial: String, val packageName: String)

/**
 * On-demand discovery of running sidekick instances: `adb devices -l` joined
 * with a /proc/net/unix scan for `@dta_sidekick_<package>` abstract sockets
 * (discovery contract §2).
 */
class SidekickDiscovery(
    private val runAdb: (List<String>) -> AdbExec.Result,
) {
    /** The socket's inode (the field before its path, D-074) and the package. */
    private val socketPattern = Regex("""(?:(\d+)\s+)?@dta_sidekick_([A-Za-z0-9._]+)""")

    companion object {
        /** Line in one device scan between the socket table and the processes Android froze. */
        const val FROZEN_MARK = DeviceScan.FROZEN_MARK
    }

    fun listDevices(): List<Device> =
        runAdb(listOf("devices", "-l")).stdout
            .lineSequence()
            .drop(1) // "List of devices attached"
            .mapNotNull { line ->
                val fields = line.trim().split(Regex("\\s+"))
                if (fields.size < 2) return@mapNotNull null
                val state = when (fields[1]) {
                    "device" -> Device.State.ONLINE
                    "offline" -> Device.State.OFFLINE
                    "unauthorized" -> Device.State.UNAUTHORIZED
                    else -> return@mapNotNull null
                }
                Device(fields[0], state)
            }
            .toList()

    /**
     * D-074: the apps of [serial] with one adb shell call (every device when null). A device that is gone
     * has none; any other failed look throws, so a watcher keeps what it knew.
     */
    fun listInstances(serial: String?): List<SidekickInstance> {
        if (serial == null) return listInstances()
        val scan = scan(serial)
        if (scan.exitCode != 0) {
            val why = (scan.stderr + scan.stdout).lowercase()
            if ("not found" in why || "offline" in why || "unauthorized" in why) return emptyList()
            throw IllegalStateException("scan of $serial failed: ${scan.stderr.trim()}")
        }
        return instancesIn(serial, scan.stdout)
    }

    /**
     * The socket table, then [FROZEN_MARK], then the processes Android froze (cgroup freezer: cached apps in the
     * background), one `pid cmdline` per line. Listing the frozen ones costs no second call, and a device
     * without the freezer's files just prints nothing after the mark.
     */
    private fun scan(serial: String): AdbExec.Result = runAdb(listOf("-s", serial, "shell", DeviceScan.SCRIPT))

    /** A frozen process keeps its listening socket but answers nothing: it is listed as [SidekickInstance.paused] until it thaws. */
    private fun instancesIn(serial: String, output: String): List<SidekickInstance> {
        val scan = DeviceScan.of(output)
        return socketPattern.findAll(scan.unix)
            .map { SidekickInstance(serial, it.groupValues[2], it.groupValues[1].ifEmpty { null }, paused = it.groupValues[2] in scan.frozen) }
            .distinctBy { it.packageName }
            .toList()
    }

    fun listInstances(): List<SidekickInstance> =
        listDevices()
            .filter { it.state == Device.State.ONLINE }
            .flatMap { device -> instancesIn(device.serial, scan(device.serial).stdout) }
}

/**
 * One adb shell answer: the socket table ([unix]), then [FROZEN_MARK], then the processes Android froze (cgroup
 * freezer: cached apps in the background), one `pid cmdline` per line. A device without the freezer's files
 * prints nothing after the mark, so [frozen] is empty.
 */
class DeviceScan(val unix: String, val frozen: Set<String>) {
    companion object {
        const val FROZEN_MARK = "--dta-frozen--"

        val SCRIPT = """
            cat /proc/net/unix
            echo $FROZEN_MARK
            for f in ${'$'}(grep -l 1 /sys/fs/cgroup/apps/uid_*/pid_*/cgroup.freeze 2>/dev/null); do
              p=${'$'}{f%/cgroup.freeze}; p=${'$'}{p##*pid_}
              echo "${'$'}p ${'$'}(tr '\0' ' ' </proc/${'$'}p/cmdline 2>/dev/null)"
            done
        """.trimIndent()

        fun of(output: String): DeviceScan {
            val mark = output.indexOf(FROZEN_MARK)
            if (mark < 0) return DeviceScan(output, emptySet())
            val frozen = output.substring(mark + FROZEN_MARK.length).lineSequence()
                .mapNotNull { it.trim().split(Regex("\\s+"), 3).getOrNull(1)?.trim('\u0000') }
                .toSet()
            return DeviceScan(output.substring(0, mark), frozen)
        }
    }
}
