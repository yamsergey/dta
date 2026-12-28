package io.yamsergey.dta.sidecar.ui.rules

import io.yamsergey.dta.present.StatementKind
import io.yamsergey.dta.present.core.rules.Rule
import io.yamsergey.dta.present.core.rules.RuleAction
import io.yamsergey.dta.present.core.rules.RuleDuration
import io.yamsergey.dta.present.core.rules.RuleScripts
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.sidecar.link.LinkState
import io.yamsergey.dta.sidecar.link.ScriptsApi

/** How the Rules title says where the app is. */
internal fun rulesAppState(state: LinkState, silent: Boolean = false): String = when (state) {
    LinkState.RUNNING -> "running"
    LinkState.PAUSED -> if (silent) "not answering" else "paused by Android"
    else -> "not running"
}

/**
 * The rules of the app (feature 081, US3): every script of the app (FR-031), one of origin rule read as the rule it was made
 * from, any other (the user's, or a rule whose header was edited away) by its name, with their hit counts. Plain Kotlin, no views: the screen reads [state] and is told through [onChange]. Calls block; the screen
 * runs them off the main thread. A rule for the next request is turned off by the sidecar after its first hit.
 */
class RulesModel(
    private val api: ScriptsApi,
    /** "<App> isn't running. This is what was recorded; rules apply when it runs again." */
    private val notRunningNote: String,
    /** The same for an app Android paused: it is there, it only does not answer. */
    private val pausedNote: String,
    /** The same for an app that did not answer and that Android did not freeze (D-404). */
    private val silentNote: String = pausedNote,
    /** Runs a task later on the thread that makes the model's calls (a pushed change arrives on the connection's reader thread). */
    private val post: (() -> Unit) -> Unit = { it() },
) {
    class Row(
        val id: String, /** Null: a script that is not a rule; it is switched here, and changed or removed where it was made. */ val rule: Rule?, val title: String, val detail: String, val enabled: Boolean, val hits: Long,
        /** Why the rule does not do all it says ("▲ degraded · not applied to …"): empty for a rule that is off. */
        val degraded: List<String> = emptyList(),
    ) {
        val isScript: Boolean get() = rule == null
    }

    class State(
        val rows: List<Row> = emptyList(),
        /** "2 rules on · delay, error", "1 rule on · delay · 1 script on", "1 script on"; null when nothing is on. */
        val bar: String? = null,
        val readOnly: Boolean = false,
        val note: String? = null,
        val error: String? = null,
        val loaded: Boolean = false,
    ) {
        /** What the rules that are on cannot do, each said once. */
        val degraded: List<String> get() = rows.flatMap { it.degraded }.distinct()
    }

    @Volatile var state = State()
        private set

    /** Told after every change of [state], on whatever thread made it. */
    @Volatile var onChange: () -> Unit = {}

    /** The rules already read, by script id and install time: a script replaced under the same id is read again. */
    private val rules = HashMap<String, Rule?>()
    /** Hits already accounted for per rule: a next-request rule acts again only when its count goes past this. */
    private val seen = HashMap<String, Long>()
    private var following: AutoCloseable? = null

    /** Reads the list and follows the changes the app pushes. */
    fun start() {
        stop()
        following = api.onChanged { list -> post { build(list) } }
        refresh()
    }

    fun stop() {
        following?.close()
        following = null
    }

    fun refresh() {
        try {
            build(api.list())
        } catch (e: Exception) {
            state = State(readOnly = api.recorded, note = if (api.recorded) why() else null, error = e.message ?: e.javaClass.simpleName, loaded = true)
            onChange()
        }
    }

    private fun why(): String = if (api.silent) silentNote else if (api.paused) pausedNote else notRunningNote

    /** What a form that would change rules says while the app is in [state]: paused or not running; null otherwise. */
    fun awayNote(state: LinkState, silent: Boolean = false): String? = when (state) {
        LinkState.PAUSED -> if (silent) silentNote else pausedNote
        LinkState.NOT_RUNNING -> notRunningNote
        else -> null
    }

    /** Whether the Rules screen takes changes, and what it says, with the app as [link] says it is now: the list may be older. */
    fun shown(link: LinkState, silent: Boolean = false): Pair<Boolean, String?> {
        val away = awayNote(link, silent)
        return (state.readOnly || away != null) to (away ?: state.note)
    }

    private fun ruleOf(info: ScriptInfo): Rule? {
        if (info.origin != ScriptOrigin.RULE) return null
        val key = "${info.id}|${info.installedAtMs}"
        if (key !in rules) rules[key] = runCatching { RuleScripts.parse(api.source(info.id)) }.getOrNull()
        return rules[key]
    }

    private fun build(list: List<ScriptInfo>) {
        val live = !api.recorded
        val kept = list.map { it to ruleOf(it) }.toMutableList()
        rules.keys.retainAll(list.map { "${it.id}|${it.installedAtMs}" }.toSet())
        for (i in kept.indices) {
            var (info, rule) = kept[i]
            // A disabled rule has nothing to answer for: its count so far is not a new hit when someone turns it on.
            if (!info.enabled || info.id !in seen) seen[info.id] = if (info.enabled) 0 else info.changes
            if (live && info.enabled && rule?.duration == RuleDuration.NEXT_REQUEST && info.changes > (seen[info.id] ?: 0)) {
                if (runCatching { api.enable(info.id, false) }.isSuccess) {
                    info = info.copy(enabled = false)
                    seen[info.id] = info.changes
                }
            }
            kept[i] = info to rule
        }
        val rows = kept.map { (info, rule) -> row(info, rule) }
        val on = rows.filter { it.enabled }
        state = State(
            rows = rows,
            bar = bar(on),
            readOnly = !live,
            note = if (live) null else why(),
            loaded = true,
        )
        onChange()
    }

    private fun row(info: ScriptInfo, rule: Rule?): Row {
        val hits = info.changes
        val counted = "$hits ${if (hits == 1L) "hit" else "hits"}"
        if (rule == null) return Row(info.id, null, info.name, "user script · $counted", info.enabled, hits, degradedOf(info))
        val where = RuleScripts.targetText(rule.target) + " · " + RuleScripts.durationText(rule.duration)
        return Row(
            id = info.id, rule = rule,
            title = RuleScripts.actionText(rule.action).replaceFirstChar { it.uppercase() },
            detail = "$where · $counted",
            enabled = info.enabled, hits = hits,
            degraded = degradedOf(info),
        )
    }

    /** The plugin's degraded statements of a script: libraries it cannot reach, and why it cannot apply at all. */
    private fun degradedOf(info: ScriptInfo): List<String> {
        if (!info.enabled) return emptyList()
        val kind = StatementKind.DEGRADED
        return (info.notApplied + listOfNotNull(info.unavailable)).map { "${kind.glyph} ${kind.word} · $it" }
    }

    private fun bar(on: List<Row>): String? {
        val rules = on.mapNotNull { it.rule }
        val scripts = on.size - rules.size
        val said = listOfNotNull(
            rules.takeIf { it.isNotEmpty() }?.let { r -> "${r.size} ${if (r.size == 1) "rule" else "rules"} on · " + r.map { kind(it.action) }.distinct().joinToString(", ") },
            scripts.takeIf { it > 0 }?.let { "$it ${if (it == 1) "script" else "scripts"} on" },
        )
        return said.joinToString(" · ").ifEmpty { null }
    }

    private fun kind(a: RuleAction): String = when (a) {
        is RuleAction.Delay -> "delay"
        is RuleAction.Slow -> "slow network"
        is RuleAction.Error -> "error"
        is RuleAction.Fail -> "fail"
        RuleAction.Offline -> "offline"
        is RuleAction.DelayMessages -> "delay messages"
        is RuleAction.PauseStream -> "pause stream"
        RuleAction.DropConnection -> "drop connection"
    }

    /** Runs a change; the answer is null when it was made, else the words to show. */
    private fun change(block: () -> Unit): String? {
        if (api.recorded) return why()
        return try {
            block()
            refresh()
            null
        } catch (e: io.yamsergey.dta.sidecar.link.NotRunningException) {
            why()
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    fun setEnabled(id: String, on: Boolean): String? = change {
        if (on) seen[id] = state.rows.firstOrNull { it.id == id }?.hits ?: 0
        api.enable(id, on)
    }

    fun turnAllOff(): String? = change { state.rows.filter { it.enabled && !it.isScript }.forEach { api.enable(it.id, false) } }

    /** Adds the rule; [degraded] is told what the app says it will not reach, when there is anything. */
    fun add(rule: Rule, degraded: (List<String>) -> Unit = {}): String? = change {
        val info = api.set(RuleScripts.name(rule), RuleScripts.generate(rule), ScriptOrigin.RULE)
        degradedOf(info).takeIf { it.isNotEmpty() }?.let(degraded)
    }

    /** Removes a rule; a script is not the sidecar's to remove. */
    fun remove(id: String): String? = change { if (state.rows.none { it.id == id && it.isScript }) api.remove(id) }
}
