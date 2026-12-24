package io.yamsergey.dta.present.script

import io.yamsergey.dta.present.Statement
import io.yamsergey.dta.present.StatementKind
import io.yamsergey.dta.present.network.EntryRows
import io.yamsergey.dta.present.network.InterventionView
import io.yamsergey.dta.present.network.arr
import io.yamsergey.dta.present.network.bool
import io.yamsergey.dta.present.network.long
import io.yamsergey.dta.present.network.o
import io.yamsergey.dta.present.network.obj
import io.yamsergey.dta.present.network.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Why a script was not installed; [line] when the error names one, to open the source there. */
data class InstallError(val message: String, val line: Int?)

/** One entry the script changed: [time], [request] (method, path and query), [change] (what it did). */
data class ChangeRow(val entryId: String, val time: String, val request: String, val change: String)

/** "Changed in this run": [rows] (at most 20), [more] entries left out ([moreExact] false: at least that many), [emptyText] when none. */
data class Changes(val rows: List<ChangeRow>, val more: Int, val moreExact: Boolean, val emptyText: String?) {
    val moreText: String? get() = if (more > 0) "$more${if (moreExact) "" else "+"} more — Show in Network →" else null

    /** "4 entries": what the list holds (a lower bound with "+" when the page is not the end); null when empty. */
    val countText: String?
        get() = (rows.size + more).takeIf { it > 0 }?.let { "$it${if (moreExact) "" else "+"} ${if (it == 1 && moreExact) "entry" else "entries"}" }
}

/** The part of the source shown first; [showAll] is the link's text when lines are left out. */
data class SourceHead(val text: String, val showAll: String?)

data class LogRow(val text: String, val error: Boolean)

/** A page of the script log; [next] continues it, [lost] states lines the ring buffer dropped. */
data class ScriptLog(val lines: List<LogRow>, val next: Long, val lost: Statement?)

/** A rule's target and action, read back from its `// dta-rule {json}` header line (the sidecar's rule editor writes it). */
data class RuleLine(val target: String, val action: String, val duration: String?) {
    /** "GET /weather/places → delay 1.5 s · until turned off". */
    val text: String get() = "$target → $action" + (duration?.let { " · $it" } ?: "")

    companion object {
        private val HEADER = Regex("""^\s*//\s*dta-rule\s+(\{.*\})\s*$""")

        /** The rule a script's source describes; null when it has no valid header (it is then a user script's look). */
        fun of(source: String?): RuleLine? {
            val line = source?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: return null
            val json = HEADER.find(line)?.groupValues?.get(1) ?: return null
            return try {
                val o = Json.parseToJsonElement(json).jsonObject
                val target = o.obj("target") ?: return null
                val action = o.obj("action") ?: return null
                RuleLine(target(target), action(action), when (o.str("duration")) {
                    "nextRequest" -> "next request"
                    "untilOff" -> "until turned off"
                    else -> null
                })
            } catch (_: Exception) {
                null
            }
        }

        private fun target(t: JsonObject): String {
            val value = t.str("value").orEmpty()
            val where = value.substringAfter("://", value).let { u -> if (u.startsWith("/")) u else "/" + u.substringAfter('/', "") }
            return when (t.str("kind")) {
                "host" -> "host " + value.substringAfter("://", value).substringBefore('/')
                "pathAnyQuery" -> listOfNotNull(t.str("method"), where.substringBefore('?')).joinToString(" ")
                else -> listOfNotNull(t.str("method"), where).joinToString(" ")
            }
        }

        private fun seconds(ms: Long): String = if (ms % 1000 == 0L) "${ms / 1000} s" else "${ms / 100 / 10.0} s"

        private fun action(a: JsonObject): String {
            val ms = a.long("ms")
            return when (val kind = a.str("kind")) {
                "delay" -> "delay " + (ms?.let(::seconds) ?: "")
                "slow" -> "slow network " + (a.long("bytesPerSecond")?.let { "${it / 1024} KB/s" } ?: "")
                "error" -> "error " + (a.long("status") ?: "")
                "fail" -> if (a.str("mode") == "timeout") "timeout" + (ms?.let { " after ${seconds(it)}" } ?: "") else "connection dropped"
                "offline" -> "offline"
                "delayMessages" -> "messages delayed " + (ms?.let(::seconds) ?: "")
                "pauseStream" -> "stream paused " + (ms?.let(::seconds) ?: "")
                "dropConnection" -> "connection dropped"
                else -> kind ?: "rule"
            }.trim()
        }
    }
}

/**
 * One script of the list (FR-013, spec 081): name, origin, whether it runs, what it did in this process run
 * ("hits" = entries it changed), what keeps it from applying, and — for a rule — its target and action. From one
 * element of `network.script.list`, or from `network.script.status` (which adds the source).
 */
data class ScriptView(
    val id: String,
    val name: String,
    /** `user` or `rule`. */
    val origin: String,
    val enabled: Boolean,
    val hits: Long,
    val handlers: String?,
    /** "12 calls · 3 changed · 1 error" (the tooltip says what a call is). */
    val counters: String,
    val statements: List<Statement>,
    /** The script's source as the daemon holds it; null in the list. */
    val source: String? = null,
    /** A rule's target and action; null for a user script. */
    val rule: RuleLine? = null,
    val installedAtMs: Long? = null,
) {
    val isRule: Boolean get() = origin == "rule"

    /** "3 hits", "1 hit" or "no hits": what the script changed in this run. */
    val hitsText: String get() = when (hits) {
        0L -> "no hits"
        1L -> "1 hit"
        else -> "$hits hits"
    }

    /** The network query that lists what this script changed in the current run. */
    val changesQuery: String get() = "script:$id run:current"

    val sourceLines: Int get() = source?.let(::countLines) ?: 0

    /** "25 lines · read-only"; null without a source. */
    val sourceCaption: String? get() = source?.let { "$sourceLines ${if (sourceLines == 1) "line" else "lines"} · read-only" }

    companion object {
        /** Feature 079: source lines and changes shown before the rest is counted (constitution X: the rest is stated). */
        const val SHOWN = 20

        /** What the counters count: the script's handler calls, not entries. */
        const val COUNTERS_TIP = "Handler calls this run. One call can change more than one entry: a WebSocket handshake is an HTTP exchange and a connection."
        private const val PAGE = 100

        private fun countLines(text: String): Int = text.removeSuffix("\n").split('\n').size.takeIf { text.isNotEmpty() } ?: 0

        /** The first [SHOWN] lines of [source]; [SourceHead.showAll] when lines are left out. */
        fun sourceHead(source: String): SourceHead {
            val lines = source.removeSuffix("\n").split('\n')
            if (lines.size <= SHOWN) return SourceHead(source.removeSuffix("\n"), null)
            return SourceHead(lines.take(SHOWN).joinToString("\n"), "Show all ${lines.size} lines")
        }

        /** The `network.list` params for what [view] changed in this run, newest first. */
        fun changesParams(view: ScriptView, base: JsonObject): JsonObject =
            JsonObject(base + mapOf("q" to JsonPrimitive(view.changesQuery), "limit" to JsonPrimitive(PAGE), "ignoreSavedFilters" to JsonPrimitive(true)))

        /** "Changed in this run" from a `network.list` page: the first [SHOWN] rows, the rest counted. [scriptId]: the script whose part of an entry names the change. */
        fun changes(page: JsonObject, zone: ZoneId = ZoneId.systemDefault(), scriptId: String? = null): Changes {
            val entries = page.arr("entries").map { it as JsonObject }
            if (entries.isEmpty()) return Changes(emptyList(), 0, true, "none")
            val rows = entries.take(SHOWN).map { e ->
                val url = e.str("url").orEmpty()
                val where = url.substringAfter("://", url).let { u -> if (u.startsWith("/")) u else "/" + u.substringAfter('/', "") }
                // An entry two scripts changed: the asked script's own part.
                val mine = e.arr("interventions").map { it.o }.let { all -> all.firstOrNull { scriptId != null && it.str("scriptId") == scriptId } ?: all.firstOrNull() }
                val change = mine?.let { i -> InterventionView.of(i, false).let { it.description ?: it.summary } } ?: ""
                ChangeRow(
                    entryId = e.str("id").orEmpty(),
                    time = e.long("timeMs")?.let { STAMP.format(Instant.ofEpochMilli(it).atZone(zone)) }.orEmpty(),
                    // The word the Network list shows: the method of an HTTP exchange, WS for a connection.
                    request = listOf(EntryRows.of(e, zone).label, where).joinToString(" "),
                    change = "✎ " + change.trimEnd('.'),
                )
            }
            val exact = (page["next"] as? JsonPrimitive)?.takeIf { it.isString } == null
            return Changes(rows, entries.size - rows.size, exact, null)
        }

        private val STAMP = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
        private val LINE = Regex("""at line (\d+)""")
        private const val NOT_COMPILED = "script does not compile: "

        /** One script from an element of `network.script.list` or from `network.script.status`; [ruleSource] stands in for the source a list leaves out. */
        fun from(info: JsonObject, ruleSource: String? = null): ScriptView {
            val enabled = (info["enabled"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: true
            val errors = info.long("errors") ?: 0
            val statements = buildList {
                if (enabled && (info["persisted"] as? JsonPrimitive)?.content == "false") {
                    add(Statement(StatementKind.DEGRADED, detail = "not saved on the device: lost when the app restarts"))
                }
                if (enabled) info.arr("notApplied").forEach { add(Statement(StatementKind.DEGRADED, detail = (it as JsonPrimitive).content)) }
                info.str("unavailable")?.let { add(Statement(StatementKind.DEGRADED, detail = it)) }
            }
            val source = info.str("source")
            val origin = info.str("origin") ?: "user"
            return ScriptView(
                id = info.str("id").orEmpty(),
                name = info.str("name") ?: info.str("id").orEmpty(),
                origin = origin,
                enabled = enabled,
                hits = info.long("changes") ?: 0,
                handlers = info.arr("handlers").map { (it as JsonPrimitive).content }.takeIf { it.isNotEmpty() }?.joinToString(", "),
                counters = "${info.long("invocations") ?: 0} calls · ${info.long("changes") ?: 0} changed · $errors " + if (errors == 1L) "error" else "errors",
                statements = statements,
                source = source,
                rule = if (origin == "rule") RuleLine.of(source ?: ruleSource) else null,
                installedAtMs = info.long("installedAtMs"),
            )
        }

        /** From the error `network.script.set` answered with. */
        fun installError(message: String): InstallError =
            InstallError(message.removePrefix(NOT_COMPILED), LINE.find(message)?.groupValues?.get(1)?.toIntOrNull())

        fun log(page: JsonObject, zone: ZoneId = ZoneId.systemDefault()): ScriptLog {
            val rows = page.arr("lines").map { element ->
                val line = element as JsonObject
                val time = STAMP.format(Instant.ofEpochMilli(line.long("timeMs") ?: 0).atZone(zone))
                val text = listOfNotNull(time, line.str("handler") ?: "-", line.str("entryId"), line.str("message")).joinToString("  ")
                LogRow(text, error = line.str("level") == "error")
            }
            val lost = page.long("skipped")?.takeIf { it > 0 }?.let { Statement(StatementKind.EVICTED, detail = "$it lines lost to the log buffer") }
            return ScriptLog(rows, page.long("next") ?: 0, lost)
        }
    }
}

/**
 * The Script tab's list (spec 081): the app's scripts in the order they run, from `network.script.list`.
 * [headline] counts them; [canTurnRulesOff] says whether "Turn all rules off" has anything to do.
 */
data class ScriptListView(val rows: List<ScriptView>, val headline: String, val canTurnRulesOff: Boolean) {
    /** The ids of the rules that are on: what "Turn all rules off" turns off. */
    val rulesOn: List<String> get() = rows.filter { it.isRule && it.enabled }.map { it.id }

    companion object {
        const val TURN_OFF = "Turn all rules off"

        /** The rules of a `network.script.list` answer: id to a key that changes when the rule is set again (its source then has to be read again). */
        fun ruleKeys(list: JsonObject): Map<String, String> =
            list.arr("scripts").map { it.o }.filter { it.str("origin") == "rule" }.associate { it.str("id").orEmpty() to "${it.str("id")}|${it.long("installedAtMs")}" }

        /** [sources]: the sources of rule scripts by id, read with `network.script.status` (the list leaves sources out). */
        fun from(list: JsonObject, sources: Map<String, String> = emptyMap()): ScriptListView {
            val rows = list.arr("scripts").map { ScriptView.from(it as JsonObject, sources[(it as JsonObject).str("id")]) }
            val on = rows.count { it.enabled }
            val headline = when {
                rows.isEmpty() -> "No network scripts"
                else -> "${rows.size} ${if (rows.size == 1) "script" else "scripts"} · $on on"
            }
            return ScriptListView(rows, headline, canTurnRulesOff = rows.any { it.isRule && it.enabled })
        }
    }
}
