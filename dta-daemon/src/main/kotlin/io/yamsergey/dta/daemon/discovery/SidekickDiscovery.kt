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
    private val uids: PackageUids,
) {
    constructor(runAdb: (List<String>) -> AdbExec.Result) : this(runAdb, PackageUids(runAdb))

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
     * The socket table, then [FROZEN_MARK], then the cgroup files of the processes Android froze (cached apps in
     * the background). No process is read. A device without the freezer's files prints nothing after the mark.
     */
    private fun scan(serial: String): AdbExec.Result = runAdb(listOf("-s", serial, "shell", DeviceScan.SCRIPT))

    /** A frozen process keeps its listening socket but answers nothing: it is listed as [SidekickInstance.paused] until it thaws. */
    private fun instancesIn(serial: String, output: String): List<SidekickInstance> {
        val scan = DeviceScan.of(output)
        val sockets = socketPattern.findAll(scan.unix).toList()
        val frozen = uids.frozenPackages(serial, scan, sockets.map { it.groupValues[2] })
        return sockets
            .map { SidekickInstance(serial, it.groupValues[2], it.groupValues[1].ifEmpty { null }, paused = it.groupValues[2] in frozen) }
            .distinctBy { it.packageName }
            .toList()
    }

    fun listInstances(): List<SidekickInstance> =
        listDevices()
            .filter { it.state == Device.State.ONLINE }
            // A device that answers nothing has no apps here and does not hide the others'.
            .flatMap { device -> try { instancesIn(device.serial, scan(device.serial).stdout) } catch (_: io.yamsergey.dta.daemon.adb.AdbTimeoutException) { emptyList() } }
}

/**
 * One adb shell answer: the socket table ([unix]), then [FROZEN_MARK], then the cgroup file of every process Android
 * froze (cgroup freezer: cached apps in the background), `/sys/fs/cgroup/apps/uid_<uid>/pid_<pid>/cgroup.freeze`.
 * The names carry the uid, so no process is read: reading `/proc/<pid>/cmdline` of a frozen process can hang. A
 * device without the freezer's files prints nothing after the mark, so [frozenUids] is empty.
 */
class DeviceScan(val unix: String, val frozen: Map<Int, Set<Int>>) {
    /** The uids with at least one frozen process. */
    val frozenUids: Set<Int> get() = frozen.keys


    companion object {
        const val FROZEN_MARK = "--dta-frozen--"

        val SCRIPT = """
            cat /proc/net/unix
            echo $FROZEN_MARK
            grep -l 1 /sys/fs/cgroup/apps/uid_*/pid_*/cgroup.freeze 2>/dev/null
            true
        """.trimIndent()

        private val cgroupLine = Regex("""/uid_(\d+)/pid_(\d+)/cgroup\.freeze""")

        fun of(output: String): DeviceScan {
            val mark = output.indexOf(FROZEN_MARK)
            if (mark < 0) return DeviceScan(output, emptyMap())
            val frozen = HashMap<Int, MutableSet<Int>>()
            for (line in output.substring(mark + FROZEN_MARK.length).lineSequence()) {
                val m = cgroupLine.find(line) ?: continue
                val uid = m.groupValues[1].toIntOrNull() ?: continue
                val pid = m.groupValues[2].toIntOrNull() ?: continue
                frozen.getOrPut(uid) { HashSet() } += pid
            }
            return DeviceScan(output.substring(0, mark), frozen)
        }
    }
}

/**
 * Which packages are frozen, without touching an app process: the scan names frozen uids, the package manager maps
 * packages to uids (`cmd package list packages -U`). The map is kept per device and asked again only when a socket
 * names a package it does not have, and then at most every [REFRESH_PAUSE_MS] (an app of another user is never in it).
 */
class PackageUids(
    private val runAdb: (List<String>) -> AdbExec.Result,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val maps = java.util.concurrent.ConcurrentHashMap<String, Map<String, Int>>()
    private val asked = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** The packages of [packages] whose uid [scan] says is frozen. No frozen uid, no call. */
    fun frozenPackages(serial: String, scan: DeviceScan, packages: Collection<String>): Set<String> {
        if (scan.frozenUids.isEmpty() || packages.isEmpty()) return emptySet()
        var map = maps[serial].orEmpty()
        val last = asked[serial]
        if (packages.any { it !in map } && (last == null || clock() - last >= REFRESH_PAUSE_MS)) {
            asked[serial] = clock()
            val r = runCatching { runAdb(listOf("-s", serial, "shell", "cmd", "package", "list", "packages", "-U")) }.getOrNull()
            if (r != null && r.exitCode == 0) parse(r.stdout).takeIf { it.isNotEmpty() }?.let { map = it; maps[serial] = it }
        }
        val candidates = packages.filter { map[it] in scan.frozenUids }.distinct()
        if (candidates.isEmpty()) return emptySet()
        // Feature 081 (A6): a frozen secondary process (a service, a push receiver) does not pause the app; only its main process does.
        val mains = mainPids(serial, candidates)
        return candidates.filter { pkg ->
            val frozenPids = scan.frozen[map[pkg]].orEmpty()
            val main = mains?.get(pkg).orEmpty()
            // The main process unknown (the question failed or timed out: a frozen process can hang it): the uid's freeze counts, as before.
            main.isEmpty() || main.any { it in frozenPids }
        }.toSet()
    }

    /** `pidof` of each package (its main process is the one named exactly like it); null when the question failed. Asked only when a frozen uid owns a socket. */
    private fun mainPids(serial: String, packages: List<String>): Map<String, Set<Int>>? {
        val safe = packages.filter { SAFE_NAME.matches(it) }
        if (safe.isEmpty()) return null
        val script = "for p in ${safe.joinToString(" ")}; do echo \"${'$'}p ${'$'}(timeout 3 pidof ${'$'}p)\"; done"
        val r = runCatching { runAdb(listOf("-s", serial, "shell", script)) }.getOrNull() ?: return null
        if (r.exitCode != 0) return null
        return r.stdout.lineSequence().map { it.trim().split(Regex("\\s+")) }.filter { it.isNotEmpty() && it[0].isNotEmpty() }
            .associate { parts -> parts[0] to parts.drop(1).mapNotNull { it.toIntOrNull() }.toSet() }
    }

    companion object {
        const val REFRESH_PAUSE_MS = 5_000L
        private val SAFE_NAME = Regex("[A-Za-z0-9_.]+")
        private val line = Regex("""^package:(\S+)\s+uid:(\d+)""")

        fun parse(output: String): Map<String, Int> =
            output.lineSequence().mapNotNull { line.find(it.trim()) }
                .associate { it.groupValues[1] to it.groupValues[2].toInt() }
    }
}
