package io.yamsergey.dta.present.script

import io.yamsergey.dta.present.Statement
import io.yamsergey.dta.present.StatementKind
import io.yamsergey.dta.present.network.EntryRows
import io.yamsergey.dta.present.network.InterventionView
import io.yamsergey.dta.present.network.arr
import io.yamsergey.dta.present.network.bool
import io.yamsergey.dta.present.network.long
import io.yamsergey.dta.present.network.obj
import io.yamsergey.dta.present.network.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

/**
 * The Script view (FR-013): the active network script, what it handles, what it did in this
 * process run, and what keeps it from applying — from `network.script.status`.
 */
data class ScriptView(
    val headline: String,
    val handlers: String?,
    val counters: String?,
    val statements: List<Statement>,
    val canClear: Boolean,
    /** Feature 079: the script's id (12 hex of its source), null when none is active. */
    val id: String? = null,
    /** Feature 079: the active script's source as the daemon holds it. */
    val source: String? = null,
) {
    /** The network query that lists what this script changed in the current run. */
    val changesQuery: String? get() = id?.let { "script:$it run:current" }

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
            if (lines.size <= SHOWN) return SourceHead(source, null)
            return SourceHead(lines.take(SHOWN).joinToString("\n"), "Show all ${lines.size} lines")
        }

        /** The `network.list` params for what the active script changed in this run, newest first. */
        fun changesParams(view: ScriptView, base: JsonObject): JsonObject? =
            view.changesQuery?.let { JsonObject(base + mapOf("q" to JsonPrimitive(it), "limit" to JsonPrimitive(PAGE), "ignoreSavedFilters" to JsonPrimitive(true))) }

        /** "Changed in this run" from a `network.list` page: the first [SHOWN] rows, the rest counted. */
        fun changes(page: JsonObject, zone: ZoneId = ZoneId.systemDefault()): Changes {
            val entries = page.arr("entries").map { it as JsonObject }
            if (entries.isEmpty()) return Changes(emptyList(), 0, true, "Nothing changed yet in this run.")
            val rows = entries.take(SHOWN).map { e ->
                val url = e.str("url").orEmpty()
                val where = url.substringAfter("://", url).let { u -> if (u.startsWith("/")) u else "/" + u.substringAfter('/', "") }
                val change = e.obj("intervention")?.let { i -> InterventionView.of(i, false).let { it.description ?: it.summary } } ?: ""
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

        private val CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss")
        private val STAMP = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
        private val LINE = Regex("""at line (\d+)""")
        private const val NOT_COMPILED = "script does not compile: "

        fun from(status: JsonObject, zone: ZoneId = ZoneId.systemDefault()): ScriptView {
            val active = status.bool("active")
            val statements = buildList {
                if (active && (status["persisted"] as? JsonPrimitive)?.content == "false") {
                    add(Statement(StatementKind.DEGRADED, detail = "not saved on the device: lost when the app restarts"))
                }
                if (active) status.arr("notApplied").forEach { add(Statement(StatementKind.DEGRADED, detail = (it as JsonPrimitive).content)) }
                status.str("unavailable")?.let { add(Statement(StatementKind.DEGRADED, detail = it)) }
            }
            if (!active) return ScriptView("No network script active", null, null, statements, canClear = false)
            val since = status.long("installedAtMs")?.let { " since " + CLOCK.format(Instant.ofEpochMilli(it).atZone(zone)) }.orEmpty()
            val handlers = status.arr("handlers").map { (it as JsonPrimitive).content }.takeIf { it.isNotEmpty() }?.joinToString(", ")
            val errors = status.long("errors") ?: 0
            val counters = "${status.long("invocations") ?: 0} calls · ${status.long("changes") ?: 0} changed · $errors " + if (errors == 1L) "error" else "errors"
            return ScriptView("Script ${status.str("id")} active$since", handlers, counters, statements, canClear = true, id = status.str("id"), source = status.str("source"))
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
