package io.yamsergey.dta.cli.format

import io.yamsergey.dta.present.network.label
import io.yamsergey.dta.present.timeline.TimelineEventText

import io.yamsergey.dta.cli.format.Style.Token
import io.yamsergey.dta.present.StatementKind
import io.yamsergey.dta.present.Statements
import io.yamsergey.dta.present.layout.NodeKind
import io.yamsergey.dta.present.layout.NodeRow
import io.yamsergey.dta.present.network.EntryKind
import io.yamsergey.dta.present.network.EntryRows
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Human-readable output per operation (design system: information.md, statements.md).
 * Works on the operation's JSON result, the same document `--json` prints, so the two can
 * never disagree on content; statements come from dta-present, shared with the plugin.
 * Unknown operations print indented JSON.
 */
class Formatters(private val style: Style) {

    fun format(operation: String, result: JsonElement): String {
        val body = formatBody(operation, result)
        // 077 FR-010 (D-305): what the structured answer says in its own words (nothing matched and what was searched, what was left out
        // and how to read it) is in the text too, when the operation's text does not say it already.
        val text = body + (if (operation in OWN_LEFT_OUT) emptyList() else dropped(result, body)).joinToString("") { "\n" + style.paint(it, Token.INK_MUTED) }.let { added ->
            val cursor = body.lastIndexOf("\nnext:")
            if (operation == "timeline.events" && cursor >= 0 && added.isNotEmpty()) return withRedaction(operation, result, body.substring(0, cursor) + added + body.substring(cursor)) else added
        }
        return withRedaction(operation, result, text)
    }

    private fun withRedaction(operation: String, result: JsonElement, text: String): String {
        val said = redactionLines(operation, result)
        if (said.isEmpty()) return text
        // A page's last line stays its cursor ("next: ..."): the statement goes above it.
        val cursor = text.lastIndexOf("\nnext:")
        return if (operation == "timeline.events" && cursor >= 0) text.substring(0, cursor) + said + text.substring(cursor) else text + said
    }

    /** The answer's `note` and `how` that [text] does not hold. */
    private fun dropped(result: JsonElement, text: String): List<String> {
        val o = result as? JsonObject ?: return emptyList()
        return listOf("note", "how").mapNotNull { k -> (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it !in text } }.distinct()
    }

    /**
     * 072 FR-004: answers whose text has no statement lines of its own say what redaction did, on a line of their own
     * (entry/body/links text carry it inside their statements).
     */
    private fun redactionLines(operation: String, result: JsonElement): String =
        if (operation !in STATES_REDACTION) ""
        else Statements.forRedaction((result as? JsonObject)?.get("redaction")).joinToString("") { "\n" + style.mark(it) }

    private fun formatBody(operation: String, result: JsonElement): String = when (operation) {
        "devices.list" -> devices(result.arr)
        "apps.list" -> apps(result.obj)
        "capability.report" -> capability(result.obj)
        "layout.tree" -> layout(result.obj)
        "network.list" -> networkList(result.obj)
        "network.search" -> networkSearch(result.obj)
        "network.entry" -> networkEntry(result.obj)
        "network.body" -> body(result.obj)
        "network.clear" -> "Cleared ${result.obj.long("clearedEntries")} entries." + (result.obj.obj("notKept")?.let { n ->
            " ${n.long("entries")} entries and ${n.long("bodies")} bodies were not on this computer yet and are gone: ${n.str("reason")}."
        } ?: "")
        "network.storage", "network.storage.set" -> storage(result.obj)
        "network.history" -> history(result.obj)
        "network.history.set" -> result.obj.let { o ->
            "The device keeps ${bytes(o.long("keepBytes") ?: 0)} and warns above ${bytes(o.long("warnBytes") ?: 0)}; it removes what this computer archived, oldest first, until the history fits."
        }
        "network.export" -> result.obj.let { o ->
            "Exported ${counted(o.long("entries"), "entry", "entries")}, ${counted(o.long("webSocketMessages"), "WebSocket message")} and ${counted(o.long("bodies"), "body", "bodies")} to ${o.str("file")}" +
                (o.long("bodiesOmitted")?.takeIf { it > 0 }?.let { "; $it ${if (it == 1L) "body" else "bodies"} left out (the file says why)" } ?: "") +
                (o.long("messagesNotExported")?.takeIf { it > 0 }?.let { "; ${counted(it, "message")} not exported: ${if (it == 1L) "its" else "their"} connection could not be read; list ${if (it == 1L) "it" else "them"} with dta network list --kinds ws-message" } ?: "") + "." +
                (o.long("recordsNotRead")?.takeIf { it > 0 }?.let { "\n${counted(it, "record")} on the device ${if (it == 1L) "was not read and is" else "were not read and are"} not in the file: the app stopped answering; export again once it runs." } ?: "") +
                // Feature 071 (FR-004): what the export covered, as the list's caption says it.
                (o["scope"]?.let { io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.HistoryScope.serializer(), it) }
                    ?.let { "\n" + io.yamsergey.dta.present.network.ScopeCaption.cli(io.yamsergey.dta.present.network.ScopeCaption.of(it, 0, filtered = false)) } ?: "") +
                (o.obj("scope")?.takeIf { deviceNotRead(o) }?.let { "\n" + style.mark(Statements.deviceNotRead(it["notRead"]?.jsonPrimitive?.content)) } ?: "") +
                (savedLine(o)?.let { "\n" + it } ?: "")
        }
        "network.script.set", "network.script.status", "network.script.enable" -> scriptStatus(result.obj)
        "network.script.list" -> scriptList(result.obj)
        "network.script.remove" -> if (result.obj.bool("removed")) "Network script removed." else "No network script with that id."
        "network.script.clear" -> (result.obj.long("removed") ?: 0).let { n -> if (n == 0L) "No network scripts to remove." else "Removed $n network ${if (n == 1L) "script" else "scripts"}." }
        "network.script.logs" -> scriptLogs(result.obj)
        "network.ws.push" -> wsPush(result.obj)
        "network.schema.add" -> schemaSet(result.obj)
        "network.schema.list" -> result.arr.joinToString("\n\n") { schemaSet(it.obj) }.ifEmpty { "No schema sets. Add one with 'dta network schema add'." }
        "network.schema.remove" -> schemaRemoved(result.obj)
        "network.schema.sync" -> schemaSync(result.obj)
        "network.mapping.add" -> mappingRow(result.obj)
        "network.mapping.list" -> result.arr.joinToString("\n") { mappingRow(it.obj) }.ifEmpty { "No mappings." }
        "network.mapping.remove" -> "Removed mapping ${result.obj.str("removed")}."
        "network.format.add" -> formatRule(result.obj)
        "network.format.list" -> result.arr.joinToString("\n") { formatRule(it.obj) }.ifEmpty { "No format rules. Add one with 'dta network format add'." }
        "network.format.remove" -> "Removed format rule ${result.obj.str("removed")}."
        "network.format.test" -> formatTest(result.obj)
        "network.filters.list", "network.filters.add", "network.filters.remove" -> savedFilters(result.obj)
        "links.list" -> linksList(result.obj)
        "links.entry" -> linkEntry(result.obj.obj("entry") ?: JsonObject(emptyMap()))
        "links.open" -> linkOpen(result.obj)
        "links.verification" -> verification(result.obj)
        "timeline.events" -> timelineEvents(result)
        "timeline.flow.start" -> flowStarted(result.obj)
        "timeline.flow.end" -> "Ended ${result.obj.str("id")} ${result.obj.str("name")}."
        "timeline.flow.rename" -> "${result.obj.str("id")} is now ${result.obj.str("name")}."
        "timeline.flow.remove" -> "Removed ${result.obj.str("removed")}. Nothing recorded is deleted."
        "timeline.enabled" -> decode(io.yamsergey.dta.protocol.timeline.TimelineSwitch.serializer(), result).let { t ->
            "Timeline ${if (t.on) "on" else "off"} for this app" + (if (t.recording) "; recording now" else "; not recording") + (t.note?.let { " ($it)" } ?: "")
        }
        "web.capture" -> WebText.switch(decode(io.yamsergey.dta.protocol.web.WebSwitch.serializer(), result))
        "layout.selection", "layout.select" -> io.yamsergey.dta.present.layout.SelectionText.text(decode(io.yamsergey.dta.protocol.layout.LayoutSelection.serializer(), result))
        "web.status" -> WebText.status(decode(io.yamsergey.dta.protocol.web.WebStatus.serializer(), result))
        "web.devtools" -> WebText.devtools(decode(io.yamsergey.dta.protocol.web.WebDevtools.serializer(), result))
        "timeline.flow.list" -> flowList(decode(io.yamsergey.dta.protocol.timeline.FlowList.serializer(), result))
        "timeline.sequence" -> io.yamsergey.dta.present.timeline.SequenceText.lines(decode(io.yamsergey.dta.protocol.timeline.SequencePage.serializer(), result)).joinToString("\n")
        "timeline.causes" -> TimelineEventText.chain(decode(io.yamsergey.dta.protocol.timeline.CauseChain.serializer(), result))
        "state.current" -> TimelineEventText.state(decode(io.yamsergey.dta.protocol.timeline.CurrentState.serializer(), result))
        "state.graph" -> TimelineEventText.graph(decode(io.yamsergey.dta.protocol.timeline.StateGraph.serializer(), result))
        "state.path" -> statePath(decode(io.yamsergey.dta.protocol.timeline.StatePath.serializer(), result))
        "data.list" -> io.yamsergey.dta.present.data.DataText.stores(decode(io.yamsergey.dta.protocol.data.StoreList.serializer(), result))
        "data.db.schema" -> io.yamsergey.dta.present.data.DataText.schema(decode(io.yamsergey.dta.protocol.data.DbSchema.serializer(), result))
        "data.db.query" -> io.yamsergey.dta.present.data.DataText.rows(decode(io.yamsergey.dta.protocol.data.QueryPage.serializer(), result))
        "data.db.exec" -> result.obj.obj("write")?.let { w -> "${w.str("store")}: ${w.str("change")}" } +
            (result.obj.obj("exec")?.long("invalidated")?.takeIf { it > 0 }?.let { "\nRoom told: $it invalidation ${if (it == 1L) "tracker re-checks its" else "trackers re-check their"} tables." } ?: "")
        "data.prefs.read" -> io.yamsergey.dta.present.data.DataText.prefs(decode(io.yamsergey.dta.protocol.data.PrefsContent.serializer(), result))
        "data.prefs.set", "data.prefs.remove", "data.proto.write", "data.files.write", "data.files.mkdir", "data.files.delete" -> result.obj.let { w ->
            "${w.str("store")}: ${w.str("change")}" + if (w.str("access") == "file") " (written to the file; the app reads it on next open)" else ""
        }
        "data.proto.read" -> result.obj.let { p ->
            PRETTY.encodeToString(JsonElement.serializer(), p["decoded"] ?: JsonNull) + "\n(${p.long("sizeBytes")} bytes; ${p.str("decodeNote") ?: ""})"
        }
        "data.files.list" -> io.yamsergey.dta.present.data.DataText.files(decode(io.yamsergey.dta.protocol.data.FileListing.serializer(), result))
        "data.files.read" -> result.obj.let { f ->
            f.str("text") ?: f.str("output")?.let { "Saved ${f.long("sizeBytes")} bytes to $it (sha256 ${f.str("sha256")})." } ?: "${f.long("sizeBytes")} bytes, binary (base64): ${f.str("base64")}"
        }
        "runtime.activities" -> io.yamsergey.dta.present.data.RuntimeText.activities(decode(io.yamsergey.dta.protocol.data.RuntimeActivities.serializer(), result))
        "runtime.navigation" -> io.yamsergey.dta.present.data.RuntimeText.navigation(decode(io.yamsergey.dta.protocol.data.NavigationState.serializer(), result))
        "runtime.viewmodels" -> result.obj["file"]?.let { f -> "Saved ${result.obj.long("viewModels")} ViewModels to ${(f as JsonObject).str("path")} (${f.long("sizeBytes")} bytes, sha256 ${f.str("sha256")})." }
            ?: io.yamsergey.dta.present.data.RuntimeText.viewModels(decode(io.yamsergey.dta.protocol.data.ViewModelList.serializer(), result))
        "runtime.viewmodel" -> io.yamsergey.dta.present.data.RuntimeText.viewModelPart(decode(io.yamsergey.dta.protocol.data.ViewModelPart.serializer(), result))
        "runtime.memory" -> io.yamsergey.dta.present.data.RuntimeText.memory(decode(io.yamsergey.dta.protocol.data.MemoryState.serializer(), result))
        "runtime.heap.snapshot" -> io.yamsergey.dta.present.data.HeapText.snapshot(decode(io.yamsergey.dta.protocol.data.HeapSnapshotAnswer.serializer(), result))
        "runtime.heap.snapshots" -> io.yamsergey.dta.present.data.HeapText.list(decode(io.yamsergey.dta.protocol.data.HeapListAnswer.serializer(), result))
        "runtime.heap.compare" -> io.yamsergey.dta.present.data.HeapText.compare(decode(io.yamsergey.dta.protocol.data.HeapCompareAnswer.serializer(), result))
        "runtime.heap.instances" -> result.obj["file"]?.let { f -> "Saved ${result.obj.long("total")} instances' page to ${(f as JsonObject).str("path")} (${f.long("sizeBytes")} bytes, sha256 ${f.str("sha256")})." }
            ?: (io.yamsergey.dta.present.data.HeapText.instances(decode(io.yamsergey.dta.protocol.data.HeapInstancesAnswer.serializer(), result)) + (result.obj.str("matched")?.let { "\n$it" } ?: ""))
        "runtime.heap.fields" -> io.yamsergey.dta.present.data.HeapText.fields(decode(io.yamsergey.dta.protocol.data.HeapFieldsAnswer.serializer(), result))
        "runtime.threads" -> io.yamsergey.dta.present.data.RuntimeText.threads(decode(io.yamsergey.dta.protocol.data.ThreadList.serializer(), result))
        "runtime.di" -> diText(result)
        "runtime.functions" -> io.yamsergey.dta.present.data.RuntimeText.functions(decode(io.yamsergey.dta.protocol.data.FunctionList.serializer(), result))
        "runtime.navigate", "runtime.back", "runtime.vm.set", "runtime.saved.set" -> result.obj.let { w -> "${w.str("change")}." }
        "runtime.invoke" -> result.obj.let { r -> r.str("error")?.let { "${r.str("id")} threw $it" } ?: "${r.str("id")}: ${r["result"]?.let { PRETTY.encodeToString(JsonElement.serializer(), it) } ?: "done"}" }
        "archive.list" -> archiveList(result.obj)
        "archive.delete" -> archiveDelete(result.obj)
        "daemon.status" -> status(result.obj)
        "daemon.stop" -> "The DTA daemon is stopping."
        else -> PRETTY.encodeToString(JsonElement.serializer(), result)
    }

    /** Feature 020: where a pushed message went and how it reached the app. */
    private fun wsPush(r: JsonObject): String {
        val how = if (r.str("delivery") == "dta-thread") "from DTA's thread after ${r.long("waitedMs")} ms (no frame arrived)"
        else "on the library's reading thread after ${r.long("waitedMs")} ms"
        return "Pushed to ${r.str("connectionId")} as entry ${r.str("entryId")}, delivered $how." +
            (r.str("listenerError")?.let { "\nThe app's listener threw: $it" } ?: "")
    }

    /**
     * Feature 071 (FR-004, D-079): what `network watch` covers, from its answer: the app's current run, saying when
     * earlier history is kept outside it, or (--archive) every run.
     */
    fun watchScopeLine(result: JsonElement?): String {
        val o = result as? JsonObject
        val archive = (o?.get("archive") as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
        if (archive) return "Watching network traffic of every run; Ctrl-C to stop."
        val scope = o?.get("scope")?.let { io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.HistoryScope.serializer(), it) }
        if (scope?.runNotKnownYet == true) return "Watching network traffic of the app's current run (not known yet: the app's history is still being read); Ctrl-C to stop."
        val outside = scope?.outside ?: 0
        val more = if (outside > 0) " (${io.yamsergey.dta.present.network.ScopeCaption.grouped(outside)} earlier entries kept; add --archive to include earlier runs)" else ""
        return "Watching network traffic of the app's current run$more; Ctrl-C to stop."
    }

    /** One live entry line for `network watch` (same columns as the list). */
    fun watchLine(event: JsonObject): String {
        Statements.forCleared(event)?.let { return style.mark(it) }
        val entry = event.obj("event")?.obj("entry") ?: return ""
        val line = entryRow(entry, absolute = true)
        val dropped = event["degraded"]?.let { "\n" + style.mark(StatementKind.DEGRADED, "events dropped: this terminal fell behind") }
        return line + (dropped ?: "")
    }

    // --- Timeline and state (features 015/016)

    private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, result: JsonElement): T =
        io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromJsonElement(serializer, result)

    private fun timelineEvents(result: JsonElement): String {
        val page = decode(io.yamsergey.dta.protocol.timeline.TimelinePage.serializer(), result)
        val off = page.sources.filter { it.state != io.yamsergey.dta.protocol.ui.SourceState.ON }
            .map { style.mark(StatementKind.DEGRADED, "${it.name} ${it.state.name.lowercase()}: ${it.reason ?: "no reason given"}") }
        val byId = page.events.associateBy { it.id }
        // 077: one line per event (compact), or the whole range in a file, in place of the events.
        val lines = page.lines ?: page.events.map { timelineLine(it, byId::get) }
        val written = page.file?.let { listOf("Wrote ${page.file!!.items ?: 0} events (${bytes(it.sizeBytes)}) to ${it.path}  sha256 ${it.sha256}") }
        val body = written ?: lines.ifEmpty { listOf(if (page.notRead != null) "No events on this computer." else "No events.") }
        val unread = listOfNotNull(page.notRead?.let { style.mark(Statements.deviceNotRead(it)) })
        val omitted = page.gapsOmitted.map { g -> style.mark(StatementKind.DEGRADED, "${g.count} pause gaps left out (${g.cause} on ${g.gapSource})") } +
            listOfNotNull(page.how?.let { style.paint(it, Token.INK_MUTED) })
        val more = if (page.more) listOf(style.paint("more: --since ${page.next}", Token.INK_MUTED)) else emptyList()
        val saved = listOfNotNull(io.yamsergey.dta.present.timeline.TimelineSavedText.notice(page.saved)?.let { style.mark(StatementKind.DEGRADED, it) })
        return (off + body + unread + omitted + more + saved + style.paint("next: ${page.next}", Token.INK_MUTED)).joinToString("\n")
    }

    /** Feature 065: which of Network's saved filters a `timeline watch` applies (said at its start and on a change). */
    fun timelineSavedLine(event: JsonObject): String {
        val saved = event["saved"] ?: return ""
        val text = io.yamsergey.dta.present.timeline.TimelineSavedText.watching(decode(io.yamsergey.dta.protocol.network.SavedFiltersApplied.serializer(), saved))
        return text?.let { style.mark(StatementKind.DEGRADED, it) }.orEmpty()
    }

    /** One live event line for `timeline watch`. */
    fun timelineEventLine(event: JsonObject): String {
        val e = event["event"] ?: return ""
        return timelineLine(decode(io.yamsergey.dta.protocol.timeline.TimelineEvent.serializer(), e)) { null }
    }

    private fun timelineLine(e: io.yamsergey.dta.protocol.timeline.TimelineEvent, lookup: (String) -> io.yamsergey.dta.protocol.timeline.TimelineEvent?): String {
        val text = TimelineEventText.line(e, lookup)
        val shown = when {
            e.source == io.yamsergey.dta.protocol.timeline.Sources.TIMELINE -> style.paint(text, Token.CAVEAT)
            e.kind == io.yamsergey.dta.protocol.timeline.Kinds.ui("window-settled") -> style.paint(text, Token.INK_MUTED)
            else -> text
        }
        return style.paint(TIME.format(Instant.ofEpochMilli(e.wallMs)), Token.INK_MUTED) + "  " + style.paint(e.id.padEnd(16), Token.INK_MUTED) + shown
    }

    private fun statePath(p: io.yamsergey.dta.protocol.timeline.StatePath): String {
        if (!p.found) return "No observed path from ${p.from} to ${p.to}."
        if (p.steps.isEmpty()) return "Already there."
        return p.steps.joinToString("\n") { t -> "${t.from} → ${t.to}  ×${t.count}  trigger ${t.triggers.firstOrNull() ?: "—"}${if (t.noKnownCause) " (no known cause)" else ""}" }
    }

    // --- Devices and apps

    /** The apps running when `apps watch` starts, one line each. */
    fun appsSnapshot(result: JsonElement): String = result.obj.arr("apps").flatMap { list ->
        val device = list.obj.str("device")
        list.obj.arr("apps").map { a ->
            val name = a.obj.str("packageName")
            // 079: an app Android froze is paused, not running; said as the watch says it when it happens.
            if (a.obj.str("state") == "paused") "$device  $name  ${style.paint("paused", Token.CAVEAT)}: frozen by Android in the background"
            else "$device  $name  running" + if (a.obj.bool("foreground")) " (foreground)" else ""
        }
    }.joinToString("\n")

    /** One `app.connection` event: device, app, state and its reason. */
    fun appEventLine(event: JsonObject): String {
        val state = event.str("state") ?: "?"
        val shown = when (state) {
            "lost", "refused", "paused" -> style.paint(state, Token.CAVEAT)
            "resumed" -> style.paint(state, Token.LIVE)
            "ended" -> style.paint(state, Token.INK_MUTED)
            else -> state
        }
        return "${event.str("device")}  ${event.str("app")}  $shown" + (event.str("reason")?.let { ": $it" } ?: "")
    }

    private fun devices(list: JsonArray): String {
        if (list.isEmpty()) return "No devices connected."
        return list.joinToString("\n") { d ->
            val o = d.obj
            listOf(o.str("serial"), o.str("state"), o.str("model")?.let { style.paint(it, Token.INK_MUTED) }).filterNotNull().joinToString("  ")
        }
    }

    private fun apps(o: JsonObject): String {
        val apps = o.arr("apps")
        val lines = apps.map { a ->
            val name = a.obj.str("packageName")!!
            if (a.obj.str("state") == "paused") "$name  ${style.paint("paused by Android in the background — open it to resume", Token.CAVEAT)}"
            else if (a.obj.bool("foreground")) "$name  ${style.paint("foreground", Token.INK_MUTED)}" else name
        }
        val foreground = o.str("foreground")
        val tail = if (foreground != null && apps.none { it.obj.str("packageName") == foreground }) {
            listOf(style.paint("foreground: $foreground (no DTA inside)", Token.INK_MUTED))
        } else {
            emptyList()
        }
        return (lines.ifEmpty { listOf("No running app on ${o.str("device")} has DTA inside.") } + tail).joinToString("\n")
    }

    private fun capability(o: JsonObject): String = buildString {
        val gaps = Statements.forCapability(o).associateBy { it.subject }
        fun capLine(name: String, status: String, reason: String?): String {
            val state = gaps[name]?.let { style.mark(it.kind, it.word) } ?: status
            return listOfNotNull(name.padEnd(16), state, reason?.let { style.paint(it, Token.INK_MUTED) }).joinToString("  ")
        }
        appendLine("${o.str("packageName")}  sidekick ${o.str("sidekickVersion")}" + (o.str("sidekickBuild")?.let { " (build $it)" } ?: ""))
        o.arr("capabilities").forEach { c ->
            val cap = c.obj
            appendLine(capLine(cap.str("name")!!, cap.str("status")!!, cap.str("reason")))
            cap.arr("libraries").forEach { l ->
                val lib = l.obj
                appendLine("  " + capLine(lib.str("name")!!, lib.str("status")!!, lib.str("reason")))
                // Feature 019: the events a partly captured library misses, at a glance; the raw detail stays in --json.
                if (lib.str("status") == "degraded") {
                    lib.arr("notCaptured").map { it.toString().trim('"') }.takeIf { it.isNotEmpty() }?.let {
                        appendLine("    " + style.paint("not captured: ${it.joinToString(", ")}", Token.INK_MUTED))
                    }
                }
            }
            cap.obj("tooling")?.let { t ->
                val origin = if (t.str("source") == "dta") "added by DTA injection" + (t.str("version")?.let { " ($it)" } ?: "") else "declared by the project"
                val state = if (t["present"]?.toString() == "true") "present" else style.mark(StatementKind.DEGRADED, "not usable")
                appendLine("  " + listOf("tooling data".padEnd(16), state, style.paint(origin, Token.INK_MUTED)).joinToString("  "))
            }
        }
    }.trimEnd()

    // --- Layout

    /** Feature 057: one `layout.watch` line: a change (time, reasons) or the signal's state. */
    fun layoutChangeLine(data: JsonObject): String = data.str("state")?.let { state ->
        "signal $state" + (data.str("reason")?.let { ": $it" } ?: "")
    } ?: ("changed " + (data.long("at")?.let { java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).toLocalTime().withNano(it.mod(1000L).toInt() * 1_000_000).toString() } ?: "?") +
        "  " + (data["reasons"] as? JsonArray)?.joinToString(",") { it.jsonPrimitive.content }.orEmpty())

    private fun layout(o: JsonObject): String = buildString {
        val screen = o.obj("screen")
        // D-186 (057 capture cost): fields joined by " · ", the capture time before the cost, the cost last.
        appendLine(
            listOfNotNull(
                "Screen ${screen?.long("widthPx")}×${screen?.long("heightPx")} px",
                screen?.str("activity"),
                "source ${o.str("source")}",
                o.obj("detail")?.let { "detail ${it.str("delivered")}" },
                o.obj("capture")?.str("taken")?.let { t -> runCatching { "captured " + java.time.LocalTime.ofInstant(Instant.parse(t), ZoneId.systemDefault()).withNano(0) }.getOrNull() },
                o.long("mainThreadMs")?.let { "$it ms on the app's main thread" } ?: "main-thread time not reported",
            ).joinToString(" · "),
        )
        o.obj("screenImage")?.let { appendLine(screenLine(it)) }
        o["screenWindows"]?.let { list ->
            val foreign = (list as JsonArray).map { it.obj }.filter { it["app"]?.jsonPrimitive?.content != "true" }
            if (foreign.isNotEmpty()) appendLine(style.paint("Not the app: " + foreign.joinToString(", ") { "${it.str("name")} (${it.str("kind")})" }, Token.INK_MUTED))
        }
        Statements.forCapture(o).forEach { appendLine(style.mark(it)) }
        val matches = o["matches"]
        if (matches is JsonArray) {
            appendLine("${matches.size} match${if (matches.size == 1) "" else "es"}")
            matches.forEach { m ->
                val ancestors = m.obj.arr("ancestors").joinToString(" › ") { it.obj.str("label") ?: "" }
                if (ancestors.isNotEmpty()) appendLine(style.paint(ancestors, Token.INK_MUTED))
                appendLine("  " + nodeLine(m.obj.obj("node")!!))
            }
        } else {
            o.arr("windows").forEach { w ->
                appendLine("window ${w.obj.str("type")}${w.obj.str("title")?.let { " \"$it\"" } ?: ""}")
                // 077 FR-016: chains come as deltas; the text shows each node's whole chain.
                tree(io.yamsergey.dta.protocol.layout.ChainDelta.rebuild(w.obj.obj("root")!!), 1)
            }
            leftOut(o)?.let { appendLine(style.paint(it, Token.INK_MUTED)) }
        }
        if (o["matches"] is JsonArray && (o["matches"] as JsonArray).isEmpty()) o.str("how")?.let { appendLine(it) }
    }.trimEnd()

    /** 077 R4: what an overview or opening left out, in this command line's words (the answer's own `how` speaks of MCP parameters). */
    private fun leftOut(o: JsonObject): String? {
        val branches = o.arr("omitted").map { it.obj }.filter { it.str("kind") == "children" }
        if (branches.isEmpty()) return null
        val nodes = branches.sumOf { it.long("count") ?: 0 }
        return "Left out: $nodes nodes in ${branches.size} branch${if (branches.size == 1) "" else "es"}. " +
            "Open one with --node <id> [--depth N] (ids are on the lines above); --form detailed, or --json, gives the whole tree."
    }

    /** Feature 014: where the image went and how the bounds line up with it. */
    private fun screenLine(image: JsonObject): String {
        val state = image.str("state")
        if (state != "present") return "Screen: not saved — $state: ${image.str("reason") ?: "no reason given"}"
        val where = image.obj("file")?.str("path") ?: "inline"
        val alignment = image.obj("alignment")?.let { a ->
            when (a.str("kind")) {
                "offset" -> "offset by ${a.long("dx") ?: 0},${a.long("dy") ?: 0}"
                "scaled" -> "scaled ×${a["scale"]?.jsonPrimitive?.content}"
                else -> a.str("kind")
            }
        } ?: "alignment unknown"
        return "Screen: $where — ${image.long("widthPx")}×${image.long("heightPx")}, $alignment"
    }

    private fun StringBuilder.tree(node: JsonObject, depth: Int) {
        val below = if (node["childrenOmitted"]?.jsonPrimitive?.content == "true") {
            val id = node.long("id")
            "  " + style.paint("[${(node.long("subtreeSize") ?: 1) - 1} nodes below" + (id?.let { ", open with --node $it" } ?: "") + "]", Token.INK_MUTED)
        } else ""
        appendLine("  ".repeat(depth) + nodeLine(node) + below)
        val chain = node.arr("callChain")
        if (chain.isNotEmpty()) {
            appendLine("  ".repeat(depth + 1) + style.paint("↳ " + chain.joinToString(" › ") { f ->
                f.obj.let { "${it.str("name")}" + (it.str("sourceFile")?.let { file -> " ($file:${it.long("lineNumber") ?: "?"})" } ?: "") }
            }, Token.INK_MUTED))
        }
        node.arr("children").forEach { tree(it.obj, depth + 1) }
    }

    private fun nodeLine(n: JsonObject): String {
        val row = NodeRow.of(n)
        val tag = style.paint(row.kind.tag, when (row.kind) {
            NodeKind.VIEW -> Token.NODE_VIEW
            NodeKind.COMPOSE -> Token.NODE_COMPOSE
            NodeKind.FALLBACK -> Token.CAVEAT
        })
        return listOfNotNull(
            tag, row.name, row.ids.joinToString(" ").ifEmpty { null }?.let { style.paint(it, Token.INK_MUTED) }, row.text,
            row.interactions.joinToString(",").ifEmpty { null }?.let { style.paint(it, Token.INK_MUTED) },
            row.source?.let { style.paint(it + callOrigin(n), Token.INK_MUTED) }, "disabled".takeIf { row.disabled },
        ).joinToString(" ") + markers(n["degraded"]).joinToString("") { " $it" }
    }

    /** Feature 054: the call site's package, or `(?)` when it could not be told app or library. */
    private fun callOrigin(n: JsonObject): String = when {
        n["unknownOrigin"]?.jsonPrimitive?.content == "true" -> " (?)"
        else -> n.str("packageName")?.let { " ($it)" }.orEmpty()
    }

    // --- Network

    /** The report whole, or (an overview: `--form concise`, or a cut one) the graphs with their binding counts and a line a binding. */
    private fun diText(result: JsonElement): String = runCatching { io.yamsergey.dta.present.data.RuntimeText.di(decode(io.yamsergey.dta.protocol.data.DiReport.serializer(), result)) }.getOrElse {
        val o = result.obj
        val graphs = o.arr("graphs").map { g -> g.obj.let { "${it.str("framework")} ${it.str("name")}: ${it["bindings"]?.jsonPrimitive?.content ?: 0} bindings" + (it.str("note")?.let { n -> " — $n" } ?: "") } }
        val bindings = (o["bindings"] as? kotlinx.serialization.json.JsonArray)?.map { b -> b.obj.let { listOfNotNull(it.str("id"), it.str("type"), it.str("kind"), it.str("graph")).joinToString("  ") } }.orEmpty()
        (graphs + bindings + listOfNotNull(o.str("note"))).joinToString("\n").ifEmpty { "No dependency-injection graph." }
    }

    private fun deviceNotRead(o: JsonObject) = o.obj("scope")?.get("deviceNotRead")?.jsonPrimitive?.content == "true"

    private fun networkList(o: JsonObject): String = buildString {
        val entries = o.arr("entries")
        val archived = o.obj("archived")
        // Empty only because this computer is behind: that comes first, not "No entries".
        val behind = o.obj("coverage")?.long("hostLagRecords")?.takeIf { it > 0 && entries.isEmpty() }
        behind?.let { appendLine(nothingYet(it)) }
        entries.forEach { e ->
            val mark = archived?.obj(e.obj.str("id") ?: "")?.let { "  " + style.mark(Statements.forArchived(it)) }.orEmpty()
            appendLine(entryRow(e.obj, absolute = false) + mark)
            hitLines(o.obj("hits")?.get(e.obj.str("id") ?: "")).forEach { appendLine(it) }
        }
        // With the device not read there may be any number of entries: the statement below says so instead.
        if (entries.isEmpty() && behind == null) appendLine(if (deviceNotRead(o)) "No entries on this computer." else "No entries.")
        // Feature 069: rows shown and the scope's size (071); matches are not counted.
        val scope = o["scope"]?.let { io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.HistoryScope.serializer(), it) }
        if (scope == null) append(style.paint("${entries.size} shown · ${o.obj("coverage")?.long("searched") ?: entries.size} in the history", Token.INK_MUTED))
        else append(style.paint(io.yamsergey.dta.present.network.ScopeCaption.cli(io.yamsergey.dta.present.network.ScopeCaption.of(scope, entries.size, filtered = true)), Token.INK_MUTED))
        if (scope?.runAllIgnored == true) append("\n" + style.paint(io.yamsergey.dta.present.network.ScopeCaption.RUN_ALL_HINT + " Add --archive to include earlier runs.", Token.INK_MUTED))
        o.str("next")?.let { append(style.paint("  next page: --before $it", Token.INK_MUTED)) }
        savedLine(o)?.let { append("\n" + style.paint(it, Token.INK_MUTED)) }
        Statements.forNetworkList(o).filterNot { behind != null && it.code == "host-lag" }.forEach { append("\n" + style.mark(it)) }
    }

    private fun nothingYet(records: Long) = "Nothing to show yet: $records records not read from the device yet. Ask again shortly."

    /** Feature 043: an answer says what the app's saved filters did to it. */
    private fun savedLine(o: JsonObject): String? {
        val saved = o.obj("saved") ?: return null
        val words = saved.arr("words").joinToString(", ") { it.jsonContent }
        return when {
            saved.bool("ignored") -> "saved filters ignored: $words"
            else -> "saved filters: $words"
        }
    }

    private fun flowStarted(o: JsonObject): String = buildString {
        val flow = o["flow"]!!.obj
        append("Started ${flow.str("id")} ${flow.str("name")}. Rows are in it by time only.")
        o["ended"]?.obj?.let { append("\nEnded ${it.str("id")} ${it.str("name")}.") }
    }

    private fun flowList(list: io.yamsergey.dta.protocol.timeline.FlowList): String {
        val lines = list.flows.map { f ->
            listOfNotNull(
                f.flow.id, f.flow.name, if (f.flow.recording) "recording" else "ended",
                io.yamsergey.dta.present.timeline.SequenceText.rows(f.rows),
                "older rows no longer kept".takeIf { f.rowsGone },
            ).joinToString("  ")
        }
        return (listOfNotNull(list.note) + lines.ifEmpty { listOf("No flows. Start one with 'dta timeline flow start'.") }).joinToString("\n")
    }

    private fun savedFilters(o: JsonObject): String = buildString {
        o.str("problem")?.let { appendLine(style.mark(io.yamsergey.dta.present.StatementKind.DEGRADED, it)) }
        val saved = o.arr("saved")
        if (saved.isEmpty()) appendLine("No saved filters. Save one with 'dta network filters add'.")
        saved.forEach { appendLine(it.jsonContent) }
        val recent = o.arr("recent")
        if (recent.isNotEmpty()) append(style.paint("recent: " + recent.joinToString(", ") { it.obj.str("word") ?: "" }, Token.INK_MUTED))
    }.trimEnd()

    /** Feature 040: where a row holds the search words, under it. */
    private fun hitLines(json: kotlinx.serialization.json.JsonElement?): List<String> =
        io.yamsergey.dta.present.network.Hits.lines(io.yamsergey.dta.present.network.Hits.of(json)) { style.paint(it, Token.ACCENT) }
            .map { "      " + style.paint("▸ ", Token.ACCENT) + it }

    /** Feature 071: one row of a streamed search as it is found: the entry's line and where it matched. */
    fun foundLines(item: JsonObject): String = buildString {
        val e = item.obj("entry") ?: return@buildString
        append(entryRow(e, absolute = false))
        item.obj("archived")?.let { append("  " + style.mark(Statements.forArchived(it))) }
        hitLines(item["hits"]).forEach { append("\n" + it) }
    }

    /** Feature 071: how a streamed search ended, under its rows: its state, scope, and what it could not read. */
    fun findEnd(page: JsonObject, shown: Int): String = buildString {
        val state = page.str("state")?.let { s -> io.yamsergey.dta.protocol.network.FindState.entries.firstOrNull { it.name.lowercase() == s } }
        val scope = page["scope"]?.let { io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.HistoryScope.serializer(), it) }
        val saved = page["saved"]?.let { io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.SavedFiltersApplied.serializer(), it) }
        // As a list: empty only because this computer is behind comes first, not "Not found".
        val behind = scope?.hostLagRecords?.takeIf { it > 0 && shown == 0 }
        if (behind != null) appendLine(nothingYet(behind))
        else if (shown == 0 && state != io.yamsergey.dta.protocol.network.FindState.STOPPED) appendLine(if (scope?.deviceNotRead == true) "Not found on this computer." else "Not found.")
        val caption = io.yamsergey.dta.present.network.ScopeCaption.of(scope, shown, filtered = true, state = state.takeIf { it != io.yamsergey.dta.protocol.network.FindState.LIMIT }, saved = saved, error = page.str("error"))
        append(style.paint(io.yamsergey.dta.present.network.ScopeCaption.cli(caption), Token.INK_MUTED))
        page.str("next")?.let { append(style.paint("  next page: --before $it", Token.INK_MUTED)) }
        if (scope?.runAllIgnored == true) append("\n" + style.paint(io.yamsergey.dta.present.network.ScopeCaption.RUN_ALL_HINT + " Add --archive to include earlier runs.", Token.INK_MUTED))
        // 077 FR-010 (D-305): what the streamed search found nothing for, in the answer's own words.
        page.str("note")?.let { append("\n" + style.paint(it, Token.INK_MUTED)) }
        page.arr("notSearched").forEach { append("\n" + style.mark(io.yamsergey.dta.present.StatementKind.DEGRADED, "not searched: ${it.jsonContent}")) }
        Statements.forScope(scope).filterNot { behind != null && it.code == "host-lag" }.forEach { append("\n" + style.mark(it)) }
        Statements.forRedaction(page["redaction"]).forEach { append("\n" + style.mark(it)) }
    }

    private fun networkSearch(o: JsonObject): String = buildString {
        val entries = o.arr("entries")
        entries.forEach { e ->
            val time = e.obj.long("timeMs")?.let { java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).toLocalTime().withNano(0).toString() } ?: ""
            appendLine(style.paint(e.obj.str("id") ?: "", Token.INK_MUTED) + "  " + time)
            hitLines(e.obj["hits"]).forEach { appendLine(it) }
        }
        if (entries.isEmpty()) appendLine(if (deviceNotRead(o)) "Not found on this computer." else "Not found.")
        append(style.paint("${entries.size} with hits shown", Token.INK_MUTED))
        o.str("next")?.let { append(style.paint("  next page: --before $it", Token.INK_MUTED)) }
        savedLine(o)?.let { append("\n" + style.paint(it, Token.INK_MUTED)) }
        o.arr("notSearched").forEach { append("\n" + style.mark(io.yamsergey.dta.present.StatementKind.DEGRADED, "not searched: ${it.jsonContent}")) }
        Statements.forNetworkList(o).forEach { append("\n" + style.mark(it)) }
    }

    // --- Links (feature 012)

    private fun linksList(o: JsonObject): String = buildString {
        val entries = o.arr("entries")
        val scope = o.obj("scope")?.takeIf { deviceNotRead(o) }
        if (entries.isEmpty()) appendLine(if (scope != null) "No links on this computer." else "No links have reached the app.")
        scope?.let { appendLine(style.mark(Statements.deviceNotRead(it["notRead"]?.jsonPrimitive?.content))) }
        val archived = o.obj("archived")
        entries.forEach { e ->
            val l = e.obj
            val mark = archived?.obj(l.str("id") ?: "")?.let { "  " + style.mark(Statements.forArchived(it)) }.orEmpty()
            appendLine(listOf(style.paint(l.str("id") ?: "", Token.INK_MUTED), l.str("uri") ?: "", style.paint(l.str("delivery") ?: "", Token.ACCENT),
                (l.str("activity") ?: "").substringAfterLast('.')).joinToString("  ") + mark)
        }
        append(style.paint("${entries.size} shown", Token.INK_MUTED))
        o.str("next")?.let { append(style.paint("  next page: --before $it", Token.INK_MUTED)) }
    }

    private fun linkEntry(l: JsonObject): String = buildString {
        appendLine(l.str("uri"))
        fun row(name: String, value: String?) { value?.takeIf { it.isNotEmpty() }?.let { appendLine(name.padEnd(12) + it) } }
        row("delivery", l.str("delivery"))
        row("activity", l.str("activity"))
        row("referrer", l.str("referrer") ?: "unknown")
        row("action", l.str("action"))
        row("categories", l.arr("categories").joinToString(", ") { it.jsonContent })
        row("flags", l.str("flags"))
        l.arr("query").takeIf { it.isNotEmpty() }?.let { q -> appendLine("query"); q.forEach { appendLine("  ${it.obj.str("name")} = ${it.obj.str("value")}") } }
        l.arr("extras").takeIf { it.isNotEmpty() }?.let { x ->
            appendLine("extras")
            x.forEach { e ->
                val ex = e.obj
                appendLine(ex.str("notRead")?.let { "  ${ex.str("key")}: " + style.mark(StatementKind.DEGRADED, "not read: $it") }
                    ?: "  ${ex.str("key")}${ex.str("type")?.let { " ($it)" } ?: ""} = ${ex.str("value")}")
            }
        }
    }.trimEnd()

    private fun linkOpen(o: JsonObject): String {
        val activity = o.str("activity")
        val main = when (o.str("outcome")) {
            "received" -> "Received by ${activity ?: o.str("packageName")}" + (o.str("recordId")?.let { " — link $it." } ?: ".")
            "other-app" -> "Opened by another app: ${o.str("packageName")}" + (activity?.let { " ($it)" } ?: "") + "."
            "chooser" -> "The system showed a chooser: several apps can open it and none is the default."
            else -> "Nothing on the device can open it."
        }
        val extra = listOfNotNull(
            o.str("reason")?.takeIf { o.str("outcome") != "received" || o.str("recordId") == null }?.let { if (o.str("outcome") == "received") it else "Why: $it" },
            o.obj("appLinks")?.let { h -> "App Links: ${h.str("host")}: ${h.str("state")}" + (h.str("reason")?.let { " ($it)" } ?: "") },
        )
        return (listOf(main) + extra).joinToString("\n")
    }

    private fun verification(o: JsonObject): String {
        if (!o.bool("available")) return o.str("reason") ?: "unavailable"
        val hosts = o.arr("hosts")
        if (hosts.isEmpty()) return o.str("reason") ?: "No App Links hosts."
        return buildString {
            hosts.forEach { h ->
                val host = h.obj
                val off = if (host["enabled"]?.toString() == "false") " · turned off by the user" else ""
                appendLine("${host.str("host")}  ${host.str("state")}" + (host.str("reason")?.let { " — $it" } ?: "") + off)
            }
            if (o["linkHandlingAllowed"]?.toString() == "false") append(style.mark(StatementKind.DEGRADED, "the user turned off opening supported links for this app"))
        }.trimEnd()
    }

    // --- Schemas from the project (feature 013)

    private fun schemaSync(o: JsonObject): String = buildString {
        val set = o.obj("set")
        if (set == null) {
            appendLine(style.mark(StatementKind.FAILED, "nothing synced"))
        } else {
            val from = set.obj("origin")?.str("path") ?: "the project"
            appendLine("${set.arr("files").size} files from $from as ${set.str("name")}" + if (o.bool("replaced")) " (replaced)" else "")
            appendLine("  types: " + set.arr("types").joinToString(", ") { it.jsonContent })
        }
        o.arr("failed").forEach { f -> appendLine(style.mark(StatementKind.DEGRADED, "not compiled") + "  ${f.obj.str("file")}: ${f.obj.str("reason")}") }
        o.long("mappings")?.takeIf { it > 0 }?.let { appendLine("$it mappings derived from the code") }
        o.arr("rejectedMappings").forEach { appendLine(style.mark(StatementKind.DEGRADED, "mapping not added") + "  ${it.jsonContent}") }
        o.arr("notes").forEach { appendLine(style.mark(StatementKind.DEGRADED, it.jsonContent)) }
        o.arr("unmappedTypes").takeIf { it.isNotEmpty() }?.let { types ->
            appendLine(style.paint("not mapped yet: ${types.joinToString(", ") { it.jsonContent }}", Token.INK_MUTED))
            append(style.paint("map the endpoints that use them: dta network mapping add --url-pattern '*/path' --part response --schema ${set?.str("name") ?: "<set>"} --type <type>", Token.INK_MUTED))
        }
    }.trimEnd()

    // --- Archive (feature 011)

    private fun archiveList(o: JsonObject): String {
        val devices = o.arr("devices")
        if (devices.isEmpty()) return "Nothing archived yet."
        return buildString {
            devices.forEach { d ->
                val dev = d.obj
                appendLine(listOfNotNull(dev.str("model"), dev.str("serial")).joinToString("  ").ifEmpty { dev.str("key") ?: "" })
                dev.arr("apps").forEach { a ->
                    appendLine("  " + a.obj.str("packageName"))
                    a.obj.arr("installations").forEach { i ->
                        val inst = i.obj
                        val version = listOfNotNull(inst.str("versionName"), inst.long("versionCode")?.let { "($it)" }).joinToString(" ").ifEmpty { "unknown version" }
                        appendLine("    $version  install ${inst.long("id")}")
                        inst.arr("epochs").forEach { e ->
                            val ep = e.obj
                            val closed = ep.long("closedMs")
                            val state = if (closed == null) style.paint("live", Token.ACCENT) else closeReason(ep.str("reason"))
                            val span = "${time(ep.long("openedMs"))} → ${closed?.let { time(it) } ?: "now"}"
                            val never = ep.long("neverReceived")?.takeIf { it > 0 }?.let { "  " + style.mark(StatementKind.DEGRADED, "$it never reached this computer") }.orEmpty()
                            appendLine("      ${ep.str("id")}  $span  $state  ${ep.long("entries")} entries  ${bytes(ep.long("bytes") ?: 0)}$never")
                        }
                    }
                }
            }
            append(style.paint("${bytes(o.long("bytes") ?: 0)} on disk; query with --archive, delete with dta archive delete", Token.INK_MUTED))
        }
    }

    /** Feature 076: where history is kept: the sentence, then the numbers. */
    private fun storage(o: JsonObject): String = buildString {
        append(o.str("statement") ?: "")
        append("\nKeep on disk: ${if (o.bool("keepOnDisk")) "on" else "off"}; new history goes to the ${o.str("active")} store.")
        o.obj("onDisk")?.takeIf { it.bool("exists") }?.let { d ->
            append("\nOn disk: ${bytes(d.long("bytes") ?: 0)}, ${d.long("entries") ?: 0} entries" + (d.long("newestMs")?.let { ", newest ${time(it)}" } ?: ""))
        }
        o.obj("moved")?.let { m -> append("\nMoved ${m.long("entries")} entries and ${m.long("bodies")} bodies to disk in ${m.long("ms")} ms.") }
        o.long("closedEpochs")?.let { append("\nClosed $it live epochs on disk; new history goes to a session store.") }
    }

    /** Feature 066: the app's history on the device and on this computer, and what deletes each archived part. */
    /** D-274 (076 contract): an epoch closed by switching Keep on disk off is named so; the others read as their code. */
    private fun closeReason(code: String?): String = when (code) {
        null -> "archived"
        "storage-switched" -> "Keep on disk turned off"
        else -> code.replace('-', ' ')
    }

    private fun history(o: JsonObject): String = buildString {
        val label = "%-15s"
        fun span(from: Long?, to: Long?) = if (from == null) null else "${time(from)} – ${to?.let { time(it) } ?: "now"}"
        val d = o.obj("device")
        if (d == null) {
            appendLine(label.format("Device") + "unknown: " + (o.str("deviceUnknown") ?: "not reported"))
        } else {
            val entries = d.long("entries") ?: 0
            val share = d.long("archivedEntries")?.takeIf { entries > 0 }?.let { "${it * 100 / entries}% archived" }
            appendLine(label.format("Device") + listOfNotNull("$entries entries", bytes(d.long("bytes") ?: 0), span(d.long("earliestMs"), d.long("latestMs")), share).joinToString(" · "))
            appendLine(label.format("") + "keeps ${bytes(d.long("keepBytes") ?: 0)}, warns above ${bytes(d.long("warnBytes") ?: 0)}")
            // Feature 068: how far behind the app the archive was lately (the channel's own delay not in it).
            // 068 FR-010 / FR-017 (D-306): the wait is stated in the words `dta network list` uses.
            if (d.bool("reading")) appendLine(label.format("") + style.mark(StatementKind.PENDING, "the app is still reading its earlier history"))
            d.long("feedLagMs")?.let { appendLine(label.format("") + style.paint("archived at most $it ms after the app wrote it (last 10 s)", Token.INK_MUTED)) }
            // 069 FR-010 (D-247): the catch-up's progress the structured answer already has.
            d.long("catchingUp")?.takeIf { it > 0 }?.let { appendLine(label.format("") + style.mark(StatementKind.NOT_CAPTURED, "Catching up: ${"%,d".format(java.util.Locale.ROOT, it)} records left to read from the device")) }
            val reason = when (d.str("trimHeld")) {
                "no-archive" -> "nothing archived yet"
                "stale-archive" -> "nothing archived since ${time(d.long("lastArchivedMs"))}"
                "unarchived" -> "what is over the budget is not archived yet"
                else -> null
            }
            if (d.bool("overWarning")) appendLine(label.format("") + style.mark(StatementKind.EVICTED, "over its warning size" + (reason?.let { ": $it" } ?: "")))
            else reason?.let { appendLine(label.format("") + style.paint("over its budget: $it", Token.INK_MUTED)) }
        }
        val a = o.obj("archive") ?: JsonObject(emptyMap())
        val since = a.long("earliestMs")?.let { "since ${time(it)}" }
        val hostOnly = o.long("hostOnly")?.takeIf { it > 0 }?.let { "$it kept here only" }
        append(label.format("This computer") + listOfNotNull("${a.long("entries") ?: 0} entries", bytes(a.long("bytes") ?: 0) + " of bodies", since, hostOnly).joinToString(" · "))
        // Feature 071: an archive made anew by its format's rule says so, with why.
        a.str("startedOver")?.let { append("\n" + label.format("") + style.mark(StatementKind.NOT_CAPTURED, "archive started over: $it")) }
        a.arr("installations").forEach { i ->
            val inst = i.obj
            val version = listOfNotNull(inst.str("versionName"), inst.long("versionCode")?.let { "($it)" }).joinToString(" ").ifEmpty { "unknown version" }
            append("\n  $version  install ${inst.long("id")}")
            inst.arr("epochs").forEach { e ->
                val ep = e.obj
                val closed = ep.long("closedMs")
                val state = if (closed == null) style.paint("live", Token.ACCENT) else closeReason(ep.str("reason"))
                val delete = if (closed == null) "" else "  " + style.paint("delete: dta archive delete --epoch ${ep.str("id")}", Token.INK_MUTED)
                append("\n    ${time(ep.long("openedMs"))} → ${closed?.let { time(it) } ?: "now"}  $state  ${ep.long("entries")} entries  ${bytes(ep.long("bytes") ?: 0)} of bodies$delete")
            }
        }
    }

    private fun archiveDelete(o: JsonObject): String {
        val r = o.obj("removed") ?: JsonObject(emptyMap())
        val what = "${r.long("epochs")} epochs, ${r.long("entries")} entries and ${r.long("bodiesFreed")} bodies (${bytes(r.long("bytesFreed") ?: 0)})" + (r.long("keptLive")?.takeIf { it > 0 }?.let { "; $it epoch${if (it == 1L) "" else "s"} on disk still open (Keep on disk is on): the live history is not deleted" } ?: "")
        return if (o.bool("confirmed")) "Removed $what." else "Would remove $what. Run again with --confirm to delete them."
    }

    private fun time(ms: Long?): String = ms?.let {
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(it))
    } ?: "?"

    /** One entry as a line; the row model is dta-present's, the same the plugin's list shows. */
    private fun entryRow(e: JsonObject, absolute: Boolean, withPayload: Boolean = false): String {
        val row = EntryRows.of(e)
        val kind = if (row.kind == EntryKind.HTTP) Token.KIND_HTTP else Token.KIND_WS
        // The URL column is the URL; a message's payload shows only under its connection.
        val name = listOfNotNull(
            row.host?.let { style.paint(it, Token.INK_MUTED) + row.path } ?: row.path,
            // Feature 038: what the message is, before its text.
            row.envelope?.takeIf { withPayload }?.label()?.takeIf { it.isNotEmpty() }?.let { "[$it]" },
            row.preview?.takeIf { withPayload }?.let { style.paint(it, Token.INK_MUTED) },
        ).filter { it.isNotEmpty() }.joinToString("  ")
        val outcome = row.outcome.statement?.let { style.mark(it.kind, it.word) } ?: when (row.outcome.token) {
            "status-client" -> style.paint(row.outcome.text, Token.STATUS_CLIENT)
            "status-server" -> style.paint(row.outcome.text, Token.STATUS_SERVER)
            else -> row.outcome.text
        }
        val marks = row.marks.shown.map { style.mark(it.kind, it.word) } + listOfNotNull(row.marks.moreLabel)
        return listOf(
            style.paint(row.id, Token.INK_MUTED), row.time, style.paint(if (style.unicode) row.kind.glyph else row.kind.ascii, kind),
            style.paint(row.verb, kind), name, outcome, style.paint(row.timing, Token.INK_MUTED), marks.joinToString(" "),
        ).filter { it.isNotEmpty() }.joinToString("  ") + if (absolute) "" else ""
    }

    private fun networkEntry(o: JsonObject): String = buildString {
        val e = o.obj("entry")!!
        appendLine(entryRow(e, absolute = true))
        val statements = Statements.forEntryDetail(o)
        statements.filter { it.kind == StatementKind.FAILED || it.kind == StatementKind.SCRIPTED }.forEach { appendLine(style.mark(it)) }
        e.str("library")?.let { appendLine(style.paint("library $it  run ${e.str("runId")}", Token.INK_MUTED)) }
        headers("Request headers", e.arr("requestHeaders"))
        e.obj("requestBody")?.let { appendLine(bodyLine("Request body", it)) }
        headers("Response headers", e.arr("responseHeaders"))
        e.obj("responseBody")?.let { appendLine(bodyLine("Response body", it)) }
        e.obj("payload")?.let { appendLine(bodyLine("Payload", it)) }
        e.obj("initiator")?.let { i ->
            appendLine(section("Initiator") + "  thread ${i.str("thread")}  ${i.str("site")}")
            val first = i.long("firstAppFrame")?.toInt()
            i.arr("frames").forEachIndexed { index, f ->
                val frame = "  " + io.yamsergey.dta.present.network.FrameText.of(f.obj.str("className"), f.obj.str("method"), f.obj.str("file"), f.obj.long("line")?.toInt())
                appendLine(if (index == first) style.paint(frame, Token.STRONG) else style.paint(frame, Token.INK_MUTED))
            }
        }
        o.arr("messages").takeIf { it.isNotEmpty() }?.let { messages ->
            appendLine(section("Messages"))
            // Features 038/039: what the messages are, and the app's format rule that reads them.
            // Feature 041: rules by name with how many they read and why not; the id for format remove/edit.
            val line = io.yamsergey.dta.present.network.FormatLine.of(io.yamsergey.dta.present.network.EntryDetail.of(o))
            val text = if (line.rules.isEmpty()) line.text.replace("not recognised", "not recognised (dta network format add)")
                else line.text + " · rule " + line.rules.joinToString(", ") { it.id }
            appendLine("  " + style.paint(text, Token.INK_MUTED))
            messages.forEach { appendLine("  " + entryRow(it.obj, absolute = true, withPayload = true)) }
        }
        statements.filter { it.kind == StatementKind.REDACTED || it.kind == StatementKind.DEGRADED || it.code == "device-not-read" }.forEach { appendLine(style.mark(it)) }
    }.trimEnd()

    private fun StringBuilder.headers(title: String, list: JsonArray) {
        if (list.isEmpty()) return
        appendLine(section(title))
        list.forEach { h -> appendLine("  ${h.obj.str("name")}: ${h.obj.str("value")}") }
    }

    private fun bodyLine(title: String, b: JsonObject): String {
        val facts = listOfNotNull(b.str("contentType"), b.str("encoding"), b.long("storedBytes")?.let(::bytes))
        val marks = Statements.forBody(JsonObject(mapOf("body" to b))).map { style.mark(it) }
        val preview = b.str("preview")?.let { "\n  " + it.replace("\n", "\n  ") } ?: ""
        return section(title) + "  " + style.paint(facts.joinToString(" · "), Token.INK_MUTED) + marks.joinToString("") { "  $it" } + preview
    }

    private fun body(o: JsonObject): String = buildString {
        val info = o.obj("body")
        appendLine(bodyLine("Body (${info?.str("part")})", info ?: JsonObject(emptyMap())).lineSequence().first())
        // Completeness and binary are on the header line; the rest follow it.
        Statements.forBody(o).filter { it.kind != StatementKind.INCOMPLETE && it.kind != StatementKind.BINARY }.forEach { appendLine(style.mark(it)) }
        o.str("file")?.let { appendLine("Wrote ${bytes(o.long("bytes") ?: 0)} to $it  sha256 ${o.str("sha256")}") }
        o.str("text")?.let { appendLine(it) }
        o.str("notRead")?.let { append(style.mark(Statements.deviceNotRead(it))) }
    }.trimEnd()

    /** One script of the list: id, name, origin, on or off, what it did in this run, and what keeps it from applying. */
    private fun scriptStatus(o: JsonObject): String = buildString {
        val view = io.yamsergey.dta.present.script.ScriptView.from(o)
        append("Network script ${view.id} \"${view.name}\" (${view.origin}) ${if (view.enabled) "on" else "off"}")
        view.installedAtMs?.let { append(" · installed ${TIME.format(Instant.ofEpochMilli(it))}") }
        view.handlers?.let { append("\nhandlers: $it") }
        view.rule?.let { append("\nrule: ${it.text}") }
        append(style.paint("\ninvocations ${o.long("invocations") ?: 0}  changes ${o.long("changes") ?: 0}  errors ${o.long("errors") ?: 0}", Token.INK_MUTED))
        if (o.bool("persisted", default = true).not()) append("\n" + style.mark(StatementKind.DEGRADED, "not persisted: lost on app restart"))
        if (view.enabled) o.arr("notApplied").forEach { append("\n" + style.mark(StatementKind.DEGRADED, it.jsonContent)) }
        o.str("unavailable")?.let { append("\n" + style.mark(StatementKind.DEGRADED, it)) }
    }

    /** The scripts in the order they run: `id  name  origin  on|off  N hits`, then what keeps one from applying. */
    private fun scriptList(o: JsonObject): String {
        val view = io.yamsergey.dta.present.script.ScriptListView.from(o)
        if (view.rows.isEmpty()) return "No network scripts. Add one with 'dta network script set <file>'."
        return buildString {
            appendLine(view.headline)
            view.rows.forEachIndexed { i, r ->
                append("${i + 1}. ${r.id}  \"${r.name}\"  ${r.origin}  ${if (r.enabled) "on" else "off"}  ${r.hitsText}")
                if (r.statements.isNotEmpty()) r.statements.forEach { append("\n   " + style.mark(it)) }
                if (i < view.rows.lastIndex) appendLine()
            }
        }
    }

    private fun scriptLogs(o: JsonObject): String = buildString {
        o.arr("lines").forEach { l ->
            val line = l.obj
            val text = "${TIME.format(Instant.ofEpochMilli(line.long("timeMs") ?: 0))}  ${line.str("scriptId")?.let { "$it  " } ?: ""}${line.str("handler") ?: "-"}  ${line.str("entryId") ?: ""}  ${line.str("message")}"
            appendLine(if (line.str("level") == "error") style.paint(text, Token.DANGER) else text)
        }
        o.long("skipped")?.takeIf { it > 0 }?.let { appendLine(style.mark(StatementKind.EVICTED, "$it lines lost to the log buffer")) }
        append(style.paint("next: --since ${o.long("next")}", Token.INK_MUTED))
    }

    private fun schemaSet(o: JsonObject): String =
        "${o.str("name")}  ${style.paint("${o.str("source")} · ${o.arr("files").size} files", Token.INK_MUTED)}\n" +
            o.arr("types").joinToString("\n") { "  ${it.jsonContent}" }

    private fun schemaRemoved(o: JsonObject): String {
        val broken = o.arr("brokenMappings")
        return "Removed schema set ${o.str("removed")}." + if (broken.isEmpty()) "" else "\n" +
            style.mark(StatementKind.DEGRADED, "now broken: ${broken.joinToString(", ") { it.obj.str("id") ?: "" }}")
    }

    private fun mappingRow(m: JsonObject): String = listOfNotNull(
        style.paint(m.str("id") ?: "", Token.INK_MUTED), m.str("urlPattern"), m.str("part"), m.str("method"), m.str("direction"),
        "→ ${m.str("type")}", style.paint("(${m.str("schema")})", Token.INK_MUTED),
        if (m.bool("builtin")) style.paint("built-in", Token.INK_MUTED) else null,
        m.str("broken")?.let { style.mark(StatementKind.DEGRADED, "broken: $it") },
    ).joinToString("  ")

    /** Feature 039: a WebSocket message format rule on one line. */
    private fun formatRule(r: JsonObject): String = listOfNotNull(
        style.paint(r.str("id") ?: "", Token.INK_MUTED), r.str("name"), r.str("urlPattern"), r.str("direction"),
        r.str("pattern")?.let { "pattern $it" },
        r.str("kind")?.let { "kind $it" }, r.str("idPath")?.let { "id $it" }, r.str("topic")?.let { "topic $it" }, r.str("payload")?.let { "payload $it" },
        r.str("payloadFormat")?.takeIf { it != "json" }?.let { "payload as $it" },
    ).joinToString("  ")

    private fun formatTest(o: JsonObject): String = buildString {
        append("Reads ${o.long("read") ?: 0} of ${o.long("of") ?: 0} messages.")
        o.str("slow")?.let { append("\n").append(style.mark(StatementKind.DEGRADED, it)) }
        o.arr("samples").forEach { s ->
            val e = io.yamsergey.dta.present.network.envelopeOf(s.obj.obj("envelope"))
            append("\n  ").append(e?.label()?.takeIf { it.isNotEmpty() }?.let { "[$it]  " } ?: "").append(io.yamsergey.dta.present.network.oneLineOf(s.obj.str("text") ?: ""))
            e?.note?.let { append("  ").append(style.paint("($it)", Token.INK_MUTED)) }
        }
        val unread = o.arr("unread")
        if (unread.isNotEmpty()) {
            append("\n").append(style.paint("not read:", Token.INK_MUTED))
            unread.forEach { append("\n  ").append(io.yamsergey.dta.present.network.oneLineOf((it as? JsonPrimitive)?.content ?: "")) }
        }
    }

    // --- Daemon

    private fun status(o: JsonObject): String = buildString {
        val identity = o.obj("identity")
        appendLine("DTA daemon ${identity?.str("version")} (build ${identity?.str("build")})  pid ${o.long("pid")}  up ${duration(o.long("uptimeMs") ?: 0)}")
        appendLine(style.paint("home ${o.str("home")}", Token.INK_MUTED))
        val adb = o.obj("adb")
        appendLine(if (adb?.bool("available") == true) "adb ${adb.str("path")}" else style.mark(StatementKind.DEGRADED, "adb unavailable: ${adb?.str("reason")}"))
        val clients = o.arr("clients")
        appendLine("clients ${clients.size}" + clients.joinToString("") { c -> "\n  ${io.yamsergey.dta.present.daemon.DaemonView.clientLine(c.obj)}" })
        val devices = o.arr("devices")
        appendLine("devices ${devices.size}" + devices.joinToString("") { d -> "\n  ${d.obj.str("serial")} ${d.obj.str("state")}${d.obj.str("model")?.let { " $it" } ?: ""}" })
        val connections = o.arr("connections")
        append("app connections ${connections.size}" + connections.joinToString("") { c -> "\n  ${c.obj.str("device")} ${c.obj.str("app")}" })
        // Feature 071: the archive was made anew when this daemon opened it.
        o.str("archiveStartedOver")?.let { append("\n" + style.mark(StatementKind.NOT_CAPTURED, "archive started over: $it")) }
    }

    // --- Shared

    /** Degradation markers (`[{capability, reason}]`) as caveat marks. */
    private fun markers(element: JsonElement?): List<String> = Statements.markers(element).map { style.mark(it) }

    private fun section(title: String) = style.paint(title, Token.STRONG)

    companion object {
        /** Operations whose text closes with its own left-out line in command-line words (flags, not parameters). */
        private val OWN_LEFT_OUT = setOf("layout.tree")
        private val STATES_REDACTION = setOf("timeline.events", "timeline.sequence", "timeline.causes", "network.export")

        private val PRETTY = Json { prettyPrint = true }

        /** How an exchange ended: shown in the status column, not among the row's marks. */
        private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

        fun bytes(n: Long): String = io.yamsergey.dta.present.Units.bytes(n)

        fun duration(ms: Long): String {
            val s = ms / 1000
            return when {
                s >= 3600 -> "${s / 3600}h ${s % 3600 / 60}m"
                s >= 60 -> "${s / 60}m ${s % 60}s"
                else -> "${s}s"
            }
        }
    }
}

private val JsonElement.obj: JsonObject get() = this as? JsonObject ?: JsonObject(emptyMap())
private val JsonElement.arr: JsonArray get() = this as? JsonArray ?: JsonArray(emptyList())
private val JsonElement.jsonContent: String get() = (this as? JsonPrimitive)?.content ?: toString()
private fun JsonObject.obj(name: String): JsonObject? = this[name] as? JsonObject
private fun JsonObject.arr(name: String): JsonArray = this[name] as? JsonArray ?: JsonArray(emptyList())
private fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
private fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.longOrNull
private fun JsonObject.bool(name: String, default: Boolean = false): Boolean = (this[name] as? JsonPrimitive)?.booleanOrNull ?: default

/** "1 entry", "2 entries" (D-442). */
private fun counted(n: Long?, one: String, many: String = one + "s"): String = "${n ?: 0} ${if (n == 1L) one else many}"
