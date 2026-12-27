package io.yamsergey.dta.sidecar.ui.rules

import io.yamsergey.dta.present.core.rules.FailMode
import io.yamsergey.dta.present.core.rules.Rule
import io.yamsergey.dta.present.core.rules.RuleAction
import io.yamsergey.dta.present.core.rules.RuleDuration
import io.yamsergey.dta.present.core.rules.RuleScripts
import io.yamsergey.dta.present.core.rules.RuleTarget
import io.yamsergey.dta.present.core.rules.TargetKind
import io.yamsergey.dta.present.core.rules.errorBody

/**
 * The Add rule sheet (feature 081, FR-030, FR-030a): what a request or a socket offers to apply to, what to do, the
 * ready values, and the [Rule] they make. Plain Kotlin; the sheet reads it and writes the choices into it.
 */
class AddRuleModel private constructor(
    /** Fixed by the entry the rule is made from; null for a new rule, where the typed address says it. */
    private val from: Boolean?,
    private val method: String?,
    address: String?,
) {
    enum class Kind(val label: String) {
        DELAY("Delay"), SLOW("Slow network"), ERROR("Error"), FAIL("Fail"), OFFLINE("Offline"),
        DELAY_MESSAGES("Delay messages"), DROP_CONNECTION("Drop connection"), PAUSE_STREAM("Pause stream"),
    }

    class ActionChoice(val kind: Kind, val label: String)

    /** One choice of "Applies to": [summary] is the line under it ("GET 127.0.0.1:8090/weather/places?*"), as it is. */
    class TargetChoice(val kind: TargetKind, val label: String, val value: String, val summary: String)

    class Preset(val label: String)

    /** The address the rule is for; a new rule without a request starts empty and the sheet asks for it. */
    var address: String? = address
        set(value) {
            field = value
            targetIndex = 1
            // Another kind of address offers other actions.
            if (actions.none { it.kind == kind }) select(actions.first().kind)
        }

    /** A WebSocket's rule, with a socket's actions. */
    val socket: Boolean get() = from ?: (address?.trim()?.substringBefore("://", "")?.lowercase() in SOCKET_SCHEMES)

    var targetIndex = 1
    var duration = RuleDuration.UNTIL_OFF
    /** The error's body: what the status says until one of the person's own is typed. */
    var body: String
        get() = typedBody ?: errorBody(status())
        set(value) { typedBody = value.takeIf { it != errorBody(status()) } }
    private var typedBody: String? = null

    private fun status(): Int = customText?.toIntOrNull()?.takeIf { it in 100..599 } ?: STATUSES.getOrNull(choice) ?: 503

    var kind: Kind = if (socket) Kind.DELAY_MESSAGES else Kind.DELAY
        private set
    private var choice = defaultChoice(kind)
    private var customText: String? = null

    val actions: List<ActionChoice>
        get() = (if (socket) listOf(Kind.DELAY_MESSAGES, Kind.DROP_CONNECTION, Kind.PAUSE_STREAM)
        else listOf(Kind.DELAY, Kind.SLOW, Kind.ERROR, Kind.FAIL, Kind.OFFLINE)).map { ActionChoice(it, it.label) }

    val durationLabels: List<String> get() = listOf(if (socket) "Next message" else "Next request", "Until turned off")

    /** Offline acts on everything: no target is asked for. */
    val targetApplies: Boolean get() = kind != Kind.OFFLINE

    val targets: List<TargetChoice> get() = targetsOf(address)

    fun select(kind: Kind) {
        this.kind = kind
        choice = defaultChoice(kind)
        customText = null
        duration = if (kind == Kind.ERROR) RuleDuration.NEXT_REQUEST else RuleDuration.UNTIL_OFF
    }

    fun presets(): List<Preset> = when (kind) {
        Kind.DELAY -> listOf("0.5 s", "1.5 s", "3 s", "10 s")
        Kind.SLOW -> listOf("10 KB/s", "50 KB/s", "200 KB/s")
        Kind.ERROR -> STATUSES.map { it.toString() }
        Kind.FAIL -> listOf("Connection dropped", "Timeout")
        Kind.DELAY_MESSAGES -> listOf("0.5 s", "2 s", "5 s")
        Kind.PAUSE_STREAM -> listOf("10 s", "30 s", "60 s")
        Kind.OFFLINE, Kind.DROP_CONNECTION -> emptyList()
    }.map(::Preset)

    /** The index of the ready value that is chosen, or -1 while a custom one is typed. */
    val chosen: Int get() = if (customText != null) -1 else choice

    fun choose(index: Int) {
        choice = index
        customText = null
    }

    /** A value of the user's own: seconds, KB/s or a status, as the kind says. */
    fun custom(text: String) {
        customText = text.trim()
    }

    /** The value being typed, for a sheet built again; null while a ready one is chosen. */
    val customValue: String? get() = customText

    /** The rule the choices make; null while something is missing or is not a number. */
    fun rule(): Rule? {
        val action = action() ?: return null
        val target = target() ?: return null
        return Rule(target, action, duration)
    }

    /** What to say when the choices make no [rule]: what is missing of the address, else the value. */
    fun missing(): String {
        val typed = address?.trim().orEmpty()
        return when {
            !targetApplies || targets.isNotEmpty() -> "Choose a value."
            typed.isNotEmpty() && typed.substringBefore("://", "").lowercase() !in SCHEMES -> "Start the address with https:// or wss://."
            else -> "Give the address the rule is for."
        }
    }

    private fun seconds(ms: Int?): Long? = customText?.let { t -> t.toDoubleOrNull()?.takeIf { it > 0 }?.let { (it * 1000).toLong() } } ?: ms?.toLong()

    private fun action(): RuleAction? {
        val custom = customText
        return when (kind) {
            Kind.DELAY -> (if (custom != null) seconds(null) else listOf(500L, 1500L, 3000L, 10_000L).getOrNull(choice))?.let { RuleAction.Delay(it) }
            Kind.SLOW -> (if (custom != null) custom.toDoubleOrNull()?.takeIf { it > 0 }?.let { (it * 1024).toLong() } else listOf(10L, 50L, 200L).getOrNull(choice)?.let { it * 1024 })?.let { RuleAction.Slow(it) }
            Kind.ERROR -> (if (custom != null) custom.toIntOrNull()?.takeIf { it in 100..599 } else STATUSES.getOrNull(choice))?.let { RuleAction.Error(it, "application/json", body) }
            Kind.FAIL -> if (custom != null) null else when (choice) { 0 -> RuleAction.Fail(FailMode.DROPPED); 1 -> RuleAction.Fail(FailMode.TIMEOUT); else -> null }
            Kind.OFFLINE -> RuleAction.Offline
            Kind.DELAY_MESSAGES -> (if (custom != null) seconds(null) else listOf(500L, 2000L, 5000L).getOrNull(choice))?.let { RuleAction.DelayMessages(it) }
            Kind.PAUSE_STREAM -> (if (custom != null) seconds(null) else listOf(10_000L, 30_000L, 60_000L).getOrNull(choice))?.let { RuleAction.PauseStream(it) }
            Kind.DROP_CONNECTION -> RuleAction.DropConnection
        }
    }

    private fun target(): RuleTarget? {
        if (kind == Kind.OFFLINE) return RuleTarget(TargetKind.HOST, "*")
        val t = targets.getOrNull(targetIndex) ?: return null
        // A host rule is for every method; a socket has none.
        val m = if (socket || t.kind == TargetKind.HOST) null else method
        return RuleTarget(t.kind, t.value, m)
    }

    private fun targetsOf(url: String?): List<TargetChoice> {
        val u = url?.trim() ?: return emptyList()
        val scheme = u.substringBefore("://", "").lowercase()
        if (scheme !in SCHEMES) return emptyList()
        val rest = u.substringAfter("://").substringBefore('#')
        val host = rest.substringBefore('/').substringBefore('?')
        if (host.isEmpty() || ' ' in u) return emptyList()
        val path = rest.substring(host.length).substringBefore('?').ifEmpty { "/" }
        val withoutQuery = "$scheme://$host$path"
        val prefix = if (!socket && method != null) "$method " else ""
        return listOf(
            TargetChoice(TargetKind.EXACT_URL, "This URL", u.substringBefore('#'), prefix + u.substringBefore('#').substringAfter("://")),
            TargetChoice(TargetKind.PATH_ANY_QUERY, path, withoutQuery, "$prefix$host$path?*"),
            TargetChoice(TargetKind.HOST, host, "$scheme://$host/", host),
        )
    }

    private fun defaultChoice(kind: Kind) = when (kind) {
        Kind.DELAY -> 1
        Kind.SLOW -> 1
        Kind.ERROR -> STATUSES.indexOf(503)
        Kind.DELAY_MESSAGES -> 1
        else -> 0
    }

    companion object {
        private val STATUSES = listOf(400, 401, 404, 429, 500, 503)
        private val SCHEMES = setOf("http", "https", "ws", "wss")
        private val SOCKET_SCHEMES = setOf("ws", "wss")

        fun forHttp(method: String, url: String) = AddRuleModel(false, method, url)
        fun forSocket(url: String) = AddRuleModel(true, null, url)

        /** A new rule from the Rules screen: the address is typed, and the rule is for any method (no request names one). */
        fun blank(socket: Boolean) = AddRuleModel(if (socket) true else null, null, null)
    }
}
