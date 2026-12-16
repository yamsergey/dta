package io.yamsergey.dta.run

import io.yamsergey.dta.client.DaemonLauncher
import io.yamsergey.dta.client.DtaHome
import io.yamsergey.dta.client.VersionInfo
import io.yamsergey.dta.protocol.ops.ClientKind

/**
 * A run against the real Gradle, device and daemon, as a client of [kind] (CLI or MCP).
 * The daemon connection lasts for the run; [disconnect] ends it.
 */
class RunEnvironment(
    kind: ClientKind,
    home: DtaHome = DtaHome.resolve(),
    version: VersionInfo = VersionInfo.current(),
    /**
     * How this host reaches the daemon. The plugin's own connect starts it from the plugin's daemon jars;
     * the default spawns from the current classpath, which in the IDE is the IDE's (no DaemonMain).
     */
    connect: suspend () -> DaemonLauncher.Connected = { DaemonLauncher(home = home, version = version).ensure(kind) },
    /** D-304: the JDK this host builds a project with (the IDE: its Gradle JDK for it); null: the environment's, then DTA's own. */
    jdkHost: JdkHost? = null,
    /** D-304: the Android SDK this host builds with (the IDE's); null: the project's and the environment's only. */
    sdkHost: SdkHost? = null,
) {
    val sidekickVersion: String = version.version
    private val daemon = ClientDaemonView(connect = connect)
    private val device = AdbDeviceActions(adb = {
        daemon.adbPath() ?: throw DaemonUnavailableException("The DTA daemon has no adb: set ANDROID_HOME or DTA_ADB and restart it with `dta daemon stop`.")
    })
    val session = RunSession(ProcessGradleRunner(), device, daemon, RunFiles(home.root), sidekickVersion, jdk = JdkPolicy(jdkHost)::choose, sdk = SdkPolicy(sdkHost)::choose)

    suspend fun disconnect() = daemon.disconnect()
}
