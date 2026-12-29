package io.yamsergey.dta.present

import io.yamsergey.dta.protocol.ops.AppRule
import io.yamsergey.dta.protocol.ops.DeviceRule
import io.yamsergey.dta.protocol.ops.SelectionStatement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The statement language (design system statements.md), in the table's order: how a value was
 * obtained or why it is incomplete. [token] names the design token of the statement's text.
 */
enum class StatementKind(val word: String, val glyph: String, val ascii: String, val token: String) {
    FALLBACK("fallback", "▲", "!", "caveat"),
    DEGRADED("degraded", "▲", "!", "caveat"),
    REDUCED_DETAIL("reduced detail", "▲", "!", "caveat"),
    INCOMPLETE("incomplete", "◐", "~", "caveat"),
    EVICTED("evicted", "▲", "!", "caveat"),
    AUTO("auto", "◌", "?", "inferred"),
    INFERRED("inferred", "◌", "?", "inferred"),
    SCRIPTED("scripted", "✎", "*", "intervened"),
    /** Feature 020: a message DTA pushed to the app; the server never sent it. */
    INJECTED("injected", "⇣", "+", "intervened"),
    REDACTED("redacted", "▒", "#", "ink-muted"),
    DECODED("decoded", "⇢", ">", "ink-muted"),
    BINARY("binary", "⧉", "b", "ink-muted"),
    FAILED("failed", "✕", "x", "status-server"),
    PENDING("pending", "…", "..", "ink-muted"),
    PROCESS_ENDED("process ended", "◼", "[]", "ink-muted"),
    /** Feature 079: Android froze the app in the background; it resumes when it is opened (amber, no action). */
    PAUSED("paused", "❚❚", "||", "caveat"),
    NOT_CAPTURED("not captured", "○", "o", "ink-muted"),
    /** Feature 061: traffic from a WebView page or a Custom Tab (word: webview / custom tab); the app's own has none. */
    SOURCE("source", "◍", "w", "ink-muted"),
}

/**
 * One statement about a result. [word] is the mark's word, [detail] the one-line text with the
 * specifics, [sentence] the plain sentence for banners and tooltips (cause and next step), [code]
 * the protocol's code verbatim when there is one, [subject] what it is about when not the row
 * itself (a library, a device).
 */
data class Statement(
    val kind: StatementKind,
    val word: String = kind.word,
    val detail: String = word,
    val code: String? = null,
    val subject: String? = null,
    private val explanation: String? = null,
) {
    val sentence: String get() = explanation ?: detail.replaceFirstChar { it.uppercase() } + "."

    /** The sentence with its code in brackets, unless the sentence already says it (feature 057). */
    val line: String get() = code?.takeUnless { sentence.contains(it, ignoreCase = true) }?.let { "$sentence ($it)" } ?: sentence
}

/** Marks of a row: at most three in table order, the rest counted (statements.md rules). */
data class Marks(val shown: List<Statement>, val more: Int) {
    val moreLabel: String? get() = if (more > 0) "+$more" else null
}

/**
 * Statements derived from operation results — the same JSON `dta … --json` prints, so the CLI,
 * the plugin and agents can never disagree on them. Every list comes back in table order.
 */
object Statements {

    const val MAX_MARKS = 3

    fun marks(statements: List<Statement>): Marks {
        val ordered = statements.sortedBy { it.kind.ordinal }
        return Marks(ordered.take(MAX_MARKS), (ordered.size - MAX_MARKS).coerceAtLeast(0))
    }

    /** A network entry (HTTP exchange, WebSocket connection or message) as listed. */
    fun forEntry(entry: JsonObject): List<Statement> = buildList {
        val bodies = listOfNotNull(entry.obj("requestBody"), entry.obj("responseBody"), entry.obj("payload"))
        bodies.firstOrNull { isGap(it) }?.let { add(incomplete(it)) }
        entry.arr("interventions").forEach { element ->
            val i = element as? JsonObject ?: return@forEach
            val changed = i.arr("changed").joinToString(", ") { it.content }
            // Called by its name, as the entry's detail calls it; the id stands in only for a script without one.
            val script = i.str("scriptName")?.takeIf { it.isNotBlank() } ?: i.str("scriptId")
            // An answer or a drop is the script's whole work, though no field "changed": the plugin's words for both.
            val instead = when { i.bool("mocked") -> "answered by"; i.bool("dropped") -> "dropped by"; else -> null }
            // A connection's own record says a script worked on its messages, or cut it.
            val onSocket = instead == null && changed.isEmpty() && entry.str("type") == "ws-connection"
            val did = if (i.bool("closedConnection") && onSocket) "connection cut by the script $script"
                else if (onSocket) "script $script acted on its messages"
                else if (instead == null) "script $script changed ${changed.ifEmpty { "nothing" }}"
                else "$instead the script $script" + (if (changed.isEmpty()) "" else ", changed $changed")
            add(Statement(StatementKind.SCRIPTED, detail = did + (i.long("delayMs")?.let { ", delayed $it ms" } ?: "") +
                (i.str("description")?.let { " — $it" } ?: "")))
        }
        entry.obj("injected")?.let { add(injected(it)) }
        if (bodies.any { it.bool("binary") }) add(Statement(StatementKind.BINARY))
        when (entry.str("state")) {
            "failed" -> add(Statement(StatementKind.FAILED, detail = entry.str("failure")?.let(FailureText::readable) ?: "failed"))
            "pending" -> add(Statement(StatementKind.PENDING))
            "process-ended" -> add(Statement(StatementKind.PROCESS_ENDED, code = "process-ended", explanation = "The app process ended before this entry finished."))
        }
        when (entry.str("library")) {
            "webview" -> add(Statement(StatementKind.SOURCE, word = "webview", detail = "from a WebView page of the app", explanation = "Recorded from one of the app's WebView pages (browser capture)."))
            "custom-tab" -> add(Statement(StatementKind.SOURCE, word = "custom tab", detail = "from a Custom Tab the app opened", explanation = "Recorded from a Custom Tab the app opened (browser capture)."))
        }
    }.ordered()

    /** Who pushed a message and how it reached the app (feature 020). */
    private fun injected(i: JsonObject): Statement {
        val who = if (i.str("by") == "script") "script ${i.str("scriptId")}" + (i.str("handler")?.let { " ($it)" } ?: "") else "the client"
        val how = if (i.str("delivery") == "dta-thread") "from DTA's thread after ${i.long("waitedMs") ?: 0} ms (no frame arrived)"
        else "on the library's reading thread after ${i.long("waitedMs") ?: 0} ms"
        return Statement(
            StatementKind.INJECTED,
            detail = "pushed by $who, not sent by the server; delivered $how",
            explanation = "DTA pushed this message to the app; the server never sent it.",
        )
    }

    /** A `network.entry` result: the entry's statements plus redaction and degradation. */
    fun forEntryDetail(detail: JsonObject): List<Statement> =
        (forEntry(detail.obj("entry") ?: JsonObject(emptyMap())) + redaction(detail["redaction"]) + markers(detail["degraded"]) +
            listOfNotNull((detail["notRead"] as? JsonPrimitive)?.content?.let(::deviceNotRead))).ordered()

    /** A `network.list` result as a whole: degradation, runs not searched, eviction. */
    /** Feature 040: what a search could not cover. */
    fun forSearch(page: io.yamsergey.dta.protocol.network.SearchPage): List<Statement> = buildList {
        page.degraded?.let { addAll(markers(io.yamsergey.dta.protocol.rpc.DtaJson.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(io.yamsergey.dta.protocol.rpc.DegradationMarker.serializer()), it))) }
        page.notSearched?.forEach { add(Statement(StatementKind.DEGRADED, detail = "not searched: $it")) }
        addAll(forScope(page.scope))
    }

    /** What an answer's scope says it did not read. */
    fun forScope(scope: io.yamsergey.dta.protocol.network.HistoryScope?): List<Statement> = listOfNotNull(
        if (scope?.deviceNotRead == true) deviceNotRead(scope.notRead) else null,
        scope?.hostLagRecords?.takeIf { it > 0 }?.let(::hostLag),
    )

    /** This computer has not read all the device holds yet: the answer may lack entries. */
    fun hostLag(records: Long) = Statement(StatementKind.PENDING, code = "host-lag", detail = "$records records not read from the device yet",
        explanation = "This computer is still reading $records journal records from the device; ask again for the rest.")

    /**
     * An answer made while the app is not running or is paused: what it recorded on the device was not read. [says] is the
     * daemon's account of an answer from its copy; without it the computer had none of the current history.
     */
    fun deviceNotRead(says: String?): Statement {
        val paused = says?.startsWith("the app is paused") == true
        return Statement(StatementKind.NOT_CAPTURED, word = if (paused) "app paused" else "app not running", code = "device-not-read",
            detail = says ?: "the app is not running: the history it recorded on the device was not read. Start the app and ask again, or read it with DTA on the device",
            explanation = says ?: ("The app is not running, so the history it recorded on the device was not read; this answer holds only what this computer has kept. " +
                "Start the app and ask again, or read and share the recorded history with DTA on the device."))
    }

    fun forNetworkList(page: JsonObject): List<Statement> = buildList {
        addAll(markers(page["degraded"]))
        page.obj("scope")?.takeIf { it.bool("deviceNotRead") == true }?.let { add(deviceNotRead((it["notRead"] as? JsonPrimitive)?.content)) }
        (page["archived"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { marks ->
            val epochs = marks.values.mapNotNull { (it as? JsonObject)?.str("epoch") }.distinct().size
            add(Statement(StatementKind.NOT_CAPTURED, word = "archived", detail = "archived history: ${marks.size} entries shown from $epochs epochs",
                explanation = "These entries are from history the device no longer has; this computer kept it. Live traffic is not shown while you look at the archive."))
        }
        val coverage = page.obj("coverage")
        coverage?.arr("notSearched")?.takeIf { it.isNotEmpty() }?.let { runs ->
            add(Statement(StatementKind.DEGRADED, detail = "not searched: ${runs.joinToString { it.content }}"))
        }
        coverage?.long("evicted")?.takeIf { it > 0 }?.let {
            // 081 (D-433): without a journal it is not the size limit that lets older entries go.
            val why = if (coverage.bool("persisted") == false) "were dropped: the app keeps this history in memory only, and only the newest entries are kept there" else "were removed by the history size limit"
            add(Statement(StatementKind.EVICTED, detail = "$it older entries evicted", code = "network-history-evicted", explanation = "$it older entries $why."))
        }
        // The host's own coverage (feature 011): what it has not read or copied, and the archive.
        coverage?.str("archivingStopped")?.let {
            add(Statement(StatementKind.DEGRADED, detail = it, explanation = "$it. The live history still works; free space on this computer, or delete archived history (dta archive delete)."))
        }
        coverage?.long("bodiesNotArchived")?.takeIf { it > 0 }?.let {
            add(Statement(StatementKind.DEGRADED, detail = "$it bodies not archived", explanation = "$it bodies left the device before this computer could copy them; their entries are kept without them."))
        }
        if (coverage?.get("deviceReading")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } == "true") {
            add(Statement(StatementKind.PENDING, code = "device-reading", detail = "the app is still reading its earlier history", explanation = "The app reads the history of its earlier runs in the background after it starts; until it is done the counts are not complete and new entries are not in the history yet. Ask again shortly."))
        }
        coverage?.long("hostLagRecords")?.takeIf { it > 0 }?.let { add(hostLag(it)) }
        coverage?.long("bodiesPending")?.takeIf { it > 0 }?.let {
            add(Statement(StatementKind.PENDING, code = "bodies-copying", detail = "$it bodies not copied to this computer yet", explanation = "$it bodies are still on the device only; they are copied in the background."))
        }
        coverage?.let { addAll(history(it)) }
        // Feature 071: an answer that states its scope says what lies outside in its caption ("earlier runs are in the archive").
        coverage?.long("archivedEpochs")?.takeIf { it > 0 && page["scope"] == null }?.let {
            add(Statement(StatementKind.NOT_CAPTURED, word = "archived", detail = "$it archived epochs not shown (archive list; --archive)",
                explanation = "This computer keeps $it earlier histories of the app (cleared, reinstalled, older builds). List them with dta archive list; include them with --archive."))
        }
    }.ordered()

    /**
     * Feature 066 (the operations contract): the device history's size against its warning size
     * and budget, why it is not trimmed, and what is kept on this computer only.
     */
    private fun history(coverage: JsonObject): List<Statement> = buildList {
        val bytes = coverage.long("deviceBytes")
        val keep = coverage.long("keepBytes")
        val warn = coverage.long("warnBytes")
        val held = coverage.str("archiveHeld")
        fun reason(): String = when {
            held == "archive-stopped" -> "this computer's archive stopped"
            held == "copy-behind" -> "this computer is still copying ${coverage.long("bodiesPending") ?: "its"} bodies"
            coverage.str("trimHeld") == "no-archive" -> "no DTA client has archived it yet"
            coverage.str("trimHeld") == "stale-archive" -> "nothing archived since " + (coverage.long("lastArchivedMs")?.let {
                Clock.dateTime(it)
            } ?: "a while")
            coverage.str("trimHeld") == "unarchived" -> "what is over the budget is not archived yet"
            else -> "it is being archived and trimmed"
        }
        if (bytes != null && warn != null && bytes > warn) {
            add(Statement(StatementKind.EVICTED, word = "device history", code = "history-large",
                detail = "device history ${Units.bytes(bytes)}, over its ${Units.bytes(warn)} warning size",
                explanation = "This app's history on the device is ${Units.bytes(bytes)}, over its warning size of ${Units.bytes(warn)}: ${reason()}. " +
                    "Connect a DTA client so it is archived and trimmed, clear it (dta network clear), or raise the budget (dta network history set)."))
        } else if (bytes != null && keep != null && bytes > keep && coverage.str("trimHeld") != null) {
            add(Statement(StatementKind.PENDING, word = "device history", code = "history-trim-held",
                detail = "the device keeps ${Units.bytes(bytes - keep)} over its ${Units.bytes(keep)} budget",
                explanation = "The device keeps ${Units.bytes(bytes - keep)} over its ${Units.bytes(keep)} budget: ${reason()}."))
        }
        coverage.long("hostOnly")?.takeIf { it > 0 }?.let {
            add(Statement(StatementKind.NOT_CAPTURED, word = "on this computer", code = "history-host-only", detail = "$it entries kept on this computer only",
                explanation = "$it entries are kept on this computer only (the device removed them after archiving); they are listed and read as before."))
        }
        coverage.long("archivedByEarlierRun")?.takeIf { it > 0 }?.let {
            add(Statement(StatementKind.NOT_CAPTURED, word = "earlier run", code = "history-earlier-run", detail = "$it entries archived by an earlier DTA run on this computer",
                explanation = "$it entries left the device after an earlier DTA run on this computer archived them; they are not in the history it keeps now (history for a session only ends with its daemon)."))
        }
        coverage.long("archivedByOther")?.takeIf { it > 0 }?.let {
            add(Statement(StatementKind.NOT_CAPTURED, word = "elsewhere", code = "history-other-host", detail = "$it entries archived by another computer",
                explanation = "$it entries left the device after another computer archived them; they are not here."))
        }
    }

    /** An entry from the archive: why its history was archived, and the app version then. */
    fun forArchived(mark: JsonObject): Statement {
        val reason = mark.str("reason")?.replace('-', ' ') ?: "archived"
        val version = mark.str("version")?.let { ", version $it" } ?: ""
        return Statement(StatementKind.NOT_CAPTURED, word = "archived", detail = "archived: $reason$version",
            explanation = "This entry is from history the device no longer has ($reason$version); this computer kept it.")
    }

    /** A `network.body` result: decoding, completeness, binary, redaction, notes. */
    fun forBody(result: JsonObject): List<Statement> = buildList {
        val info = result.obj("body") ?: JsonObject(emptyMap())
        if (isGap(info)) add(incomplete(info))
        val decoding = result.obj("decoding")
        when (decoding?.str("outcome")) {
            "decoded" -> add(Statement(StatementKind.DECODED, detail = "decoded as ${decoding.str("format")}" +
                (decoding.str("type")?.let { " $it" } ?: "") + (decoding.str("schema")?.let { " (schema $it)" } ?: "") +
                // Feature 013: whose schema it was; an archived body is decoded with today's.
                (decoding.str("origin")?.let { " · schemas from $it" } ?: "")))
            "decoded-with-warnings" -> add(Statement(StatementKind.DEGRADED,
                detail = "decoded as ${decoding.str("type")} with warnings: ${decoding.arr("warnings").joinToString("; ") { it.content }}"))
            "not-decoded" -> add(Statement(StatementKind.DEGRADED, detail = "not decoded: ${decoding.str("reason")}"))
        }
        if (info.bool("binary") && decoding?.str("outcome") != "decoded") add(Statement(StatementKind.BINARY))
        result.str("note")?.let { add(Statement(StatementKind.DEGRADED, detail = it)) }
        addAll(redaction(result["redaction"]))
        addAll(markers(result["degraded"]))
    }.ordered()

    /** A `layout.tree` result's capture: fallback, foreground mismatch, reduced detail, degradation. */
    fun forCapture(layout: JsonObject): List<Statement> = buildList {
        layout.str("fallbackReason")?.let {
            add(Statement(StatementKind.FALLBACK, detail = "fallback: $it",
                // D-193 (057 US4-AS4): a reason that already says "build it with DTA" is not followed by the same sentence.
                explanation = if (it.contains("build it with DTA", ignoreCase = true)) "Layout from the system fallback: $it. That shows Compose names and source lines."
                else "Layout from the system fallback: $it. Build it with DTA to see Compose names and source lines."))
        }
        layout.str("foregroundMismatch")?.let { add(Statement(StatementKind.DEGRADED, detail = it)) }
        addAll(markers(layout["degraded"]))
        layout.obj("detail")?.let { d ->
            if (d.str("requested") != d.str("delivered")) {
                add(Statement(StatementKind.REDUCED_DETAIL, detail = "detail ${d.str("requested")} reduced to ${d.str("delivered")}",
                    explanation = "Detail ${d.str("requested")} was requested; ${d.str("delivered")} was delivered."))
            }
        }
    }.ordered()

    /** A `capability.report` result: every capability or library that is not fully available. */
    fun forCapability(report: JsonObject): List<Statement> = buildList {
        fun gap(name: String, status: String, reason: String?, known: String? = null) {
            if (status == "available") return
            if (name == "grpc") {
                add(Statement(StatementKind.NOT_CAPTURED, detail = listOfNotNull("$name not captured", reason).joinToString(": "), subject = name))
            } else {
                val code = known ?: Degradations.codeIn(reason)
                add(Statement(StatementKind.DEGRADED, word = status, detail = listOfNotNull("$name $status", reason).joinToString(": "), subject = name,
                    code = code, explanation = Degradations.explain(code)))
            }
        }
        report.arr("capabilities").forEach { c ->
            val cap = c.asObj()
            gap(cap.str("name") ?: "?", cap.str("status") ?: "?", cap.str("reason"))
            cap.arr("libraries").forEach { l ->
                l.asObj().let {
                    // Feature 019: a library missing some events is partial; one missing all of them is unavailable.
                    val known = when {
                        it["notCaptured"] == null -> null
                        it.str("status") == "degraded" -> io.yamsergey.dta.protocol.layout.DegradationCodes.NETWORK_LIBRARY_PARTIAL
                        else -> io.yamsergey.dta.protocol.layout.DegradationCodes.NETWORK_LIBRARY_UNAVAILABLE
                    }
                    gap(it.str("name") ?: "?", it.str("status") ?: "?", it.str("reason"), known)
                }
            }
        }
    }.ordered()

    /** A `network.cleared` event (any client cleared the app's history); null for other events. */
    fun forCleared(data: JsonObject): Statement? {
        val cleared = data.obj("cleared") ?: return null
        val n = cleared.long("clearedEntries") ?: 0
        val text = "History cleared by ${data.str("by") ?: "a client"}: $n ${if (n == 1L) "entry" else "entries"} removed."
        return Statement(StatementKind.EVICTED, word = "cleared", detail = text, explanation = text)
    }

    /** Degradation markers (`[{capability, reason}]`): the reason is the protocol code, explained by [Degradations]. */
    /**
     * What the plugin's Network tab shows (user decision, 2026-11-03): no "degraded" marks there, as
     * they misled more than they told; CLI and MCP results keep them for agents.
     */
    fun forNetworkTab(statements: List<Statement>): List<Statement> =
        statements.filter { it.kind != StatementKind.DEGRADED && it.code !in ARCHIVING }

    /**
     * Feature 068 (research R8): the archiving's own state, not the answer's. The plugin tells a
     * lasting wait with the IDE's background task and a large device history with a notification;
     * CLI and MCP results keep these statements.
     */
    private val ARCHIVING = setOf("device-reading", "host-lag", "bodies-copying", "history-trim-held", "history-large", "history-host-only")

    fun markers(element: JsonElement?): List<Statement> = (element as? JsonArray).orEmpty().map { m ->
        val marker = m.asObj()
        val reason = marker.str("reason")
        // D-211 (V3): a reason may be "code: what changed": the code's sentence, then what changed.
        val code = Degradations.codeOf(reason)
        val specifics = if (code != null && reason != code) reason!!.substring(code.length).trimStart(':', ' ').takeIf { it.isNotBlank() } else null
        Statement(StatementKind.DEGRADED, detail = "${marker.str("capability")}: $reason", code = code ?: reason,
            explanation = Degradations.explain(code)?.let { sentence -> if (specifics != null) "$sentence What changed: ${specifics.trimEnd('.')}." else sentence })
    }

    /** The statement of an answer's `redaction` (072 FR-004): what was masked for agents, or that the setting is off. */
    fun forRedaction(element: JsonElement?): List<Statement> = redaction(element)

    private fun redaction(element: JsonElement?): List<Statement> {
        val r = element as? JsonObject ?: return emptyList()
        val forAgents = r.bool("forAgents")
        if (!r.bool("applied", default = true)) {
            return listOf(Statement(StatementKind.DEGRADED, detail = if (forAgents) "not redacted: redaction for agents is off in the plugin's settings" else "not redacted"))
        }
        // Feature 072: each masked place carries its fingerprint (the answer's masks show it too); a count says how much was hidden.
        val masked = (r["masked"] as? JsonArray)?.size ?: 0
        val withheld = r.arr("withheld").takeIf { it.isNotEmpty() }?.let { "; withheld: " + it.joinToString(", ") { w -> w.content } } ?: ""
        val lead = if (forAgents) "redacted for agents: $masked values masked (fingerprints: search redacted:#…)" else "redacted: $masked values masked"
        return listOf(Statement(StatementKind.REDACTED, detail = lead + withheld))
    }

    /** A capture gap; a body the app did not read (023) states nothing. */
    private fun isGap(body: JsonObject) = body.str("completeness").let { it != null && it != "complete" && it != "not-read" }

    private fun incomplete(body: JsonObject): Statement {
        val completeness = body.str("completeness")!!
        return Statement(StatementKind.INCOMPLETE, word = completeness, detail = "$completeness: ${body.str("completenessReason")}")
    }

    private fun List<Statement>.ordered() = sortedBy { it.kind.ordinal }
}

private val JsonElement.content: String get() = (this as? JsonPrimitive)?.content ?: toString()
private fun JsonElement.asObj(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())
private fun JsonObject.obj(name: String): JsonObject? = this[name] as? JsonObject
private fun JsonObject.arr(name: String): JsonArray = this[name] as? JsonArray ?: JsonArray(emptyList())
private fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
private fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.longOrNull
private fun JsonObject.bool(name: String, default: Boolean = false): Boolean = (this[name] as? JsonPrimitive)?.booleanOrNull ?: default
