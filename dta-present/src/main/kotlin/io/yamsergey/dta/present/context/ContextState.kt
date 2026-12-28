package io.yamsergey.dta.present.context

import io.yamsergey.dta.present.StatementKind
import io.yamsergey.dta.protocol.ops.AppConnectionEvent
import io.yamsergey.dta.protocol.ops.AppInfo
import io.yamsergey.dta.protocol.ops.AppList
import io.yamsergey.dta.protocol.ops.AppRule
import io.yamsergey.dta.protocol.ops.DeviceInfo
import io.yamsergey.dta.protocol.ops.DeviceRule
import io.yamsergey.dta.protocol.ops.SelectionStatement

/** The app's link to the daemon, as the daemon last reported it (`app.connection`, `apps.list`). */
enum class Connection { UNKNOWN, CONNECTED, LOST, REFUSED, ENDED, NO_DTA, PAUSED }

enum class DaemonPhase { STARTING, CONNECTED, REPLACED, CONFLICT, FAILED }

/** The connection as the context line shows it: a dot and a word in [token]'s colour, the reason as its tooltip. */
data class ConnectionLine(val text: String, val token: String, val reason: String?, /** 079: the text for a narrow window, before only the dot. */ val short: String? = null)

/** 079: what a tab that needs the live app says while Android has the app paused in the background. */
object PausedTexts {
    /** [what]: what comes back (`screen and views`, `objects`, `data`). */
    fun title(what: String) = "The app is paused by Android in the background. Its $what come back when you open the app."
    const val hint = "Network history stays readable meanwhile."
    const val REASON = "frozen by Android in the background"
    fun banner(app: String) = "$app is paused by Android in the background. It resumes by itself when you open the app; traffic captured so far stays here."
    const val BANNER_SHORT = "Paused by Android in the background. It resumes when you open the app; traffic so far stays here."
}

data class DaemonInfo(val phase: DaemonPhase = DaemonPhase.STARTING, val version: String? = null, val message: String? = null, val action: String? = null)

/**
 * What injection did for the app's module in the last IDE build (the injection contract); OFF
 * when turned off, NOT_RUN when a build ran without the init script's report.
 */
/** [PROJECT_VERSION_DIFFERS]: the project declares its own sidekick, of a version other than the release DTA adds. */
enum class InjectionOutcome { OFF, INJECTED, PROJECT_PROVIDED, PROJECT_VERSION_DIFFERS, UNRESOLVED, UNSUPPORTED, NOT_RUN }

/** A whole-view statement: cause and next step, in the statement's colours, with an optional action. */
data class Banner(val kind: StatementKind, val text: String, val action: String? = null, /** Feature 075 (H3): the same statement in one line, for a narrow window. */ val short: String? = null)

/** What changes the context (data-model ContextState). */
sealed interface ContextEvent {
    data class DaemonConnected(val version: String) : ContextEvent
    data class DaemonReplaced(val by: String) : ContextEvent
    data class DaemonConflict(val message: String) : ContextEvent
    /** [action] names what the banner offers: "Start" when the daemon was stopped, else "Retry". */
    data class DaemonFailed(val message: String, val action: String = "Retry") : ContextEvent
    data class Devices(val devices: List<DeviceInfo>) : ContextEvent
    data class Apps(val apps: AppList) : ContextEvent
    data class DeviceChosen(val serial: String) : ContextEvent
    data class AppChosen(val pkg: String) : ContextEvent
    /** The selection an operation result reported. */
    data class Selected(val selection: SelectionStatement) : ContextEvent
    data class AppConnection(val event: AppConnectionEvent) : ContextEvent
    /** [outcome] null: injection is on and no build has reported yet. [sidecar] (081): what became of the on-device screen, when it was asked for. */
    data class Injection(val outcome: InjectionOutcome?, val reason: String?, val sidecar: String? = null) : ContextEvent
}

/**
 * The context line every view shares: device · app · connection (what DTA chose automatically
 * is not marked: the pickers show it), and the banner for whatever applies to the whole view. Liveness comes only from
 * what the daemon reports (constitution II); [generation] grows when device or app changes, so
 * views drop their results and query again.
 */
data class ContextState(
    val device: String? = null,
    val deviceModel: String? = null,
    val deviceRule: DeviceRule? = null,
    val devices: List<DeviceInfo>? = null,
    val app: String? = null,
    val appRule: AppRule? = null,
    val connection: Connection = Connection.UNKNOWN,
    /** The last connection event of each device and app, whichever was chosen then. */
    val knownConnections: Map<Pair<String?, String?>, AppConnectionEvent> = emptyMap(),
    val connectionReason: String? = null,
    val daemon: DaemonInfo = DaemonInfo(),
    val injection: InjectionOutcome? = null,
    val injectionReason: String? = null,
    val injectionSidecar: String? = null,
    val generation: Int = 0,
    /**
     * Feature 057 (US4): a package in front of the chosen app — a launcher, a system dialog, another
     * app without DTA — that the context does not follow away from an app with DTA.
     */
    val inFront: String? = null,
    /** 079: the apps of the chosen device that Android paused, by package, as the last apps list and events told. */
    val appStates: Map<String, String> = emptyMap(),
    /** 081 (D-427): the app with DTA the project showed last, kept by the IDE across its restarts. */
    val rememberedApp: String? = null,
    /** 081 (D-426): the apps seen with DTA, by device: a stopped one is not listed and is still an app with DTA. A daemon's end keeps them. */
    val seenDta: Set<Pair<String, String>> = emptySet(),
) {
    /** The mark the app combo shows at the right of [pkg]: `paused`, or none. */
    fun appMark(pkg: String): String? = if (appStates[pkg] == "paused") "paused" else null

    /** "<package> is in front of <app>", while one is. */
    val frontLine: String? get() = inFront?.let { f -> app?.let { "$f is in front of $it" } }

    fun reduce(event: ContextEvent): ContextState = when (event) {
        is ContextEvent.DaemonConnected -> copy(daemon = DaemonInfo(DaemonPhase.CONNECTED, event.version))
        // The app's connection was the daemon's: none is known until a daemon reports one again (D-102: also under a
        // conflict or a replacement, not only when the daemon failed).
        is ContextEvent.DaemonReplaced -> daemonGone().copy(daemon = daemon.copy(phase = DaemonPhase.REPLACED, message = event.by))
        is ContextEvent.DaemonConflict -> daemonGone().copy(daemon = daemon.copy(phase = DaemonPhase.CONFLICT, message = event.message))
        is ContextEvent.DaemonFailed -> daemonGone().copy(daemon = daemon.copy(phase = DaemonPhase.FAILED, message = event.message, action = event.action))
        is ContextEvent.Devices -> devicesChanged(event.devices)
        is ContextEvent.Apps -> appsChanged(event.apps)
        is ContextEvent.DeviceChosen -> if (event.serial == device) copy(deviceRule = DeviceRule.NAMED) else
            switched(device = event.serial, deviceRule = DeviceRule.NAMED, app = null, appRule = null)
                .copy(deviceModel = devices?.firstOrNull { it.serial == event.serial }?.model)
        is ContextEvent.AppChosen -> if (event.pkg == app) copy(appRule = AppRule.NAMED) else
            switched(device, deviceRule, event.pkg, AppRule.NAMED)
        is ContextEvent.Selected -> {
            val s = event.selection
            val next = if (s.device != device || s.app != app) switched(s.device, s.deviceRule, s.app, s.appRule) else this
            next.copy(deviceRule = s.deviceRule, appRule = s.appRule)
        }
        is ContextEvent.AppConnection -> {
            val e = event.event
            // Remembered for every app: it may connect a moment before it becomes the chosen one (the foreground look lags).
            val marks = if (e.device != device) appStates else when (e.state) {
                "paused" -> appStates + (e.app to "paused")
                "resumed", "connected", "ended" -> appStates - e.app
                else -> appStates
            }
            val had = if (e.state == "connected") seenDta + (e.device to e.app) else seenDta
            val seen = copy(knownConnections = knownConnections + ((e.device to e.app) to e), appStates = marks, seenDta = had)
            if (e.device != device || e.app != app) seen else seen.copy(connection = connectionOf(e.state), connectionReason = e.reason)
        }
        is ContextEvent.Injection -> copy(injection = event.outcome, injectionReason = event.reason, injectionSidecar = event.sidecar)
    }

    /** No daemon answers for the app any more: its connection is unknown (no DTA inside stays: it is the app's, not the daemon's). */
    private fun daemonGone() = copy(
        connection = if (connection == Connection.NO_DTA) connection else Connection.UNKNOWN, connectionReason = null, knownConnections = emptyMap(),
    )

    private fun devicesChanged(list: List<DeviceInfo>): ContextState {
        val online = list.filter { it.state == "online" }
        val kept = online.firstOrNull { it.serial == device }
        val next = when {
            kept != null -> this
            online.size == 1 -> switched(online.single().serial, DeviceRule.ONLY_DEVICE, null, null)
            else -> switched(null, null, null, null)
        }
        val chosen = online.firstOrNull { it.serial == next.device }
        return next.copy(devices = list, deviceModel = chosen?.model)
    }

    private fun appsChanged(apps: AppList): ContextState {
        if (apps.device != device) return this
        val withDta = apps.apps.map { it.packageName }.toSet()
        val foreground = apps.foreground
        val front = foreground?.takeIf { it != app }
        val states = apps.apps.filter { it.state == AppInfo.PAUSED }.associate { it.packageName to AppInfo.PAUSED }
        // 081 (D-426, D-427): an app seen with DTA, or the one the IDE showed last, is still one while it is stopped.
        fun had(pkg: String) = pkg == rememberedApp || (apps.device to pkg) in seenDta
        // Nothing is being worked on in front: no app, or the home screen. Another app without DTA there is followed, as before.
        val idle = foreground == null || apps.foregroundHome
        val next = when {
            appRule == AppRule.NAMED && app != null -> copy(inFront = front)
            // Feature 057: an app with DTA stays chosen while something without DTA is in front of it.
            front != null && front !in withDta && app != null && app in withDta -> copy(inFront = front)
            app != null && app != foreground && app !in withDta && idle && had(app) -> copy(inFront = front)
            app == null && rememberedApp != null && idle && foreground != rememberedApp ->
                switched(device, deviceRule, rememberedApp, AppRule.FOREGROUND).copy(inFront = foreground)
            foreground == app -> copy(appRule = foreground?.let { AppRule.FOREGROUND }, inFront = null)
            else -> switched(device, deviceRule, foreground, foreground?.let { AppRule.FOREGROUND }).copy(inFront = null)
        }
        val chosen = next.app
        // D-210: an app the daemon has told a connection of is not "without DTA" while its new process (am start -S) is not listed yet.
        val told = chosen != null && (chosen in withDta || (next.device to chosen) in knownConnections)
        // Not listed and not told of: stopped. Its DTA screen in front says it has DTA; in front itself otherwise, it runs without.
        val stopped = chosen != null && !told && ((apps.foregroundSidecar && chosen == foreground) || (chosen != foreground && had(chosen)))
        // 079: the list is the first word on an app Android froze before the plugin looked; a later list that has it running again clears it.
        val listed = next.copy(appStates = states, seenDta = seenDta + withDta.map { apps.device to it })
        return when {
            chosen != null && !told && !stopped -> listed.copy(connection = Connection.NO_DTA, connectionReason = null)
            stopped -> listed.copy(connection = Connection.ENDED, connectionReason = NOT_RUNNING)
            chosen != null && states.containsKey(chosen) -> listed.copy(connection = Connection.PAUSED, connectionReason = PausedTexts.REASON)
            listed.connection == Connection.NO_DTA || listed.connection == Connection.PAUSED || listed.connectionReason == NOT_RUNNING ->
                listed.copy(connection = Connection.UNKNOWN, connectionReason = null)
            else -> listed
        }
    }

    /** A different device or app: everything that described the old one goes. */
    private fun switched(device: String?, deviceRule: DeviceRule?, app: String?, appRule: AppRule?) = copy(
        device = device, deviceRule = deviceRule, app = app, appRule = appRule,
        connection = knownConnections[device to app]?.let { connectionOf(it.state) } ?: Connection.UNKNOWN,
        connectionReason = knownConnections[device to app]?.reason, generation = generation + 1,
        appStates = if (device == this.device) appStates else emptyMap(),
    )

    /** Injection in one line (Daemon tab): on or off, and what the last build did. */
    val injectionLine: String
        get() = when (injection) {
            InjectionOutcome.OFF -> "off"
            null -> "on — the last build has not been reported yet"
            InjectionOutcome.NOT_RUN -> "on — the last build did not run the DTA init script"
            else -> "on — " + injection.name.lowercase().replace('_', '-') + (injectionReason?.let { ": $it" } ?: "") +
                (injectionSidecar?.let { " · dta-sidecar $it" } ?: "")
        }

    /** The app's connection at a glance; null until the daemon reports one. */
    val connectionLine: ConnectionLine?
        get() {
            val (word, token) = when (connection) {
                Connection.UNKNOWN -> return null
                Connection.CONNECTED -> "connected" to "live"
                Connection.LOST -> "lost" to "status-server"
                Connection.REFUSED -> "refused" to "status-server"
                Connection.ENDED -> "ended" to "ink-muted"
                Connection.NO_DTA -> "no DTA" to "caveat"
                Connection.PAUSED -> "paused in background" to "caveat"
            }
            return ConnectionLine("● $word", token, connectionReason, short = if (connection == Connection.PAUSED) "● paused" else null)
        }

    val banner: Banner?
        get() = when (daemon.phase) {
            DaemonPhase.FAILED -> Banner(StatementKind.FAILED, daemon.message ?: "The DTA daemon did not start.", action = daemon.action ?: "Retry")
            DaemonPhase.CONFLICT -> Banner(StatementKind.FAILED, daemon.message ?: "The running DTA daemon is a different version.", action = "Retry")
            DaemonPhase.REPLACED -> Banner(StatementKind.DEGRADED, "The DTA daemon was replaced by ${daemon.message ?: "a newer version"}; reconnecting.")
            DaemonPhase.STARTING -> Banner(StatementKind.PENDING, "Starting the DTA daemon…")
            DaemonPhase.CONNECTED -> contextBanner()
        }

    private fun contextBanner(): Banner? {
        val online = devices?.filter { it.state == "online" }.orEmpty()
        return when {
            devices != null && online.isEmpty() ->
                Banner(StatementKind.DEGRADED, "No device connected. Start an emulator or connect a device with USB debugging.")
            device == null && online.size > 1 ->
                Banner(StatementKind.DEGRADED, "${online.size} devices are connected. Choose a device in the context bar.")
            device == null || app == null -> null
            // Before the app starts, from the build's report: its own sidekick is not the release this plugin brings.
            injection == InjectionOutcome.PROJECT_VERSION_DIFFERS && injectionReason != null &&
                connection != Connection.CONNECTED && connection != Connection.REFUSED && connection != Connection.LOST ->
                Banner(StatementKind.DEGRADED, injectionReason)
            connection == Connection.NO_DTA -> Banner(StatementKind.DEGRADED, noDta(app), short = "This app has no DTA: add it to the debug build.")
            connection == Connection.REFUSED -> Banner(
                StatementKind.FAILED,
                // The daemon's reason names its own remedy (an old or mismatched sidekick, spec 001 FR-003).
                connectionReason?.let { "$app refused the connection: $it" }
                    ?: "$app refused the connection (no reason given). Build the app with the same DTA release as this plugin.",
            )
            connection == Connection.LOST -> Banner(
                StatementKind.DEGRADED,
                "The connection to $app was lost: ${connectionReason ?: "no reason given"}. DTA reconnects when the app answers again.",
            )
            connection == Connection.PAUSED -> Banner(StatementKind.PAUSED, PausedTexts.banner(app), short = PausedTexts.BANNER_SHORT)
            connection == Connection.ENDED && connectionReason == NOT_RUNNING -> Banner(StatementKind.PROCESS_ENDED, "$app is not running. Run it again to see it live.")
            connection == Connection.ENDED -> Banner(StatementKind.PROCESS_ENDED, "$app ended. Run it again; traffic captured so far stays here.")
            else -> null
        }
    }

    private fun noDta(app: String): String = "$app has no DTA inside. " + when (injection) {
        InjectionOutcome.OFF -> "Injection is off: turn it on in Settings › Tools › DTA and run the debug build again."
        InjectionOutcome.UNRESOLVED -> "Injection could not add DTA: ${injectionReason ?: "the library did not resolve"}. The build ran without it."
        InjectionOutcome.UNSUPPORTED -> "Injection could not handle this project: ${injectionReason ?: "no reason given"}. Add io.github.yamsergey:dta-sidekick to debugImplementation."
        InjectionOutcome.NOT_RUN -> "The last build did not run the DTA init script, so it could not add DTA. Run the debug build from Android Studio, or add io.github.yamsergey:dta-sidekick to debugImplementation."
        InjectionOutcome.PROJECT_PROVIDED, InjectionOutcome.PROJECT_VERSION_DIFFERS, InjectionOutcome.INJECTED -> "The last debug build had DTA; run that build on this device."
        null -> "Run the app's debug build from Android Studio to add DTA, or add io.github.yamsergey:dta-sidekick to debugImplementation."
    }

    private companion object {
        /** The reason of an app that is stopped and whose end nobody reported (a daemon or an IDE started after it). */
        const val NOT_RUNNING = "not running"
    }

    private fun connectionOf(state: String) = when (state) {
        "connected" -> Connection.CONNECTED
        "lost" -> Connection.LOST
        "refused" -> Connection.REFUSED
        "ended" -> Connection.ENDED
        "paused" -> Connection.PAUSED
        "resumed" -> Connection.CONNECTED
        else -> Connection.UNKNOWN
    }
}
