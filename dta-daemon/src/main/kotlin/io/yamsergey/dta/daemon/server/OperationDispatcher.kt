package io.yamsergey.dta.daemon.server

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import io.yamsergey.dta.daemon.network.proto.DerivedMappingWire
import io.yamsergey.dta.daemon.network.proto.OriginKind
import io.yamsergey.dta.daemon.network.proto.ProtoDiscovery
import io.yamsergey.dta.daemon.network.proto.SchemaOrigin
import io.yamsergey.dta.daemon.network.proto.SyncResult
import io.yamsergey.dta.daemon.store.DeleteTarget
import io.yamsergey.dta.daemon.store.LiveEpochException
import io.yamsergey.dta.protocol.network.ArchiveDeletion
import io.yamsergey.dta.protocol.network.ArchiveListing
import io.yamsergey.dta.protocol.network.ArchiveScope
import io.yamsergey.dta.daemon.AdbUnavailableException
import io.yamsergey.dta.daemon.connection.ConnectException
import io.yamsergey.dta.daemon.connection.ConnectionLostException
import io.yamsergey.dta.daemon.connection.RequestTimeoutException
import io.yamsergey.dta.daemon.connection.isStall
import io.yamsergey.dta.daemon.connection.SidekickRpcException
import io.yamsergey.dta.daemon.network.BinaryBodyException
import io.yamsergey.dta.daemon.network.BodyNotDecodedException
import io.yamsergey.dta.daemon.network.BodyOutput
import io.yamsergey.dta.daemon.network.BodyResult
import io.yamsergey.dta.daemon.network.proto.BodyMapping
import io.yamsergey.dta.daemon.network.proto.BodyMappingSpec
import io.yamsergey.dta.daemon.network.proto.MappingPart
import io.yamsergey.dta.daemon.network.proto.SchemaException
import io.yamsergey.dta.daemon.network.proto.SchemaInput
import io.yamsergey.dta.daemon.network.proto.SchemaSet
import io.yamsergey.dta.protocol.layout.DetailLevel
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.LayoutFilter
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.ClearResult
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.NetworkFilter
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.ScriptLogPage
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptList
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.answers.AnswerForm
import io.yamsergey.dta.protocol.layout.CaptureInfo
import io.yamsergey.dta.protocol.layout.withChildren
import io.yamsergey.dta.protocol.layout.CaptureSource
import io.yamsergey.dta.daemon.layout.LayoutOverview
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import io.yamsergey.dta.protocol.ops.AppList
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.ops.Catalog
import io.yamsergey.dta.protocol.ops.ClientErrorCodes
import io.yamsergey.dta.protocol.ops.DeviceInfo
import io.yamsergey.dta.protocol.ops.OperationSpec
import io.yamsergey.dta.protocol.ops.ParamType
import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.ErrorCodes
import io.yamsergey.dta.protocol.rpc.IdentityReport
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

/**
 * Runs catalog operations against the library (feature 008): validates params against the
 * catalog, resolves device and app through the [Selector], calls [ops], wraps the result in
 * [Selected], and turns library failures into [ClientException]s that name the next step.
 */
class OperationDispatcher(
    private val ops: DaemonOperations,
    private val selector: Selector,
    /** Names DTA in exported files (HAR creator). */
    private val version: String = "dev",
    /** Feature 072: the agents' setting; answers to agent kinds follow it. */
    val agents: io.yamsergey.dta.daemon.AgentSettings = io.yamsergey.dta.daemon.AgentSettings.inMemory(),
    /** Feature 076: where history is kept; only the plugin changes it. */
    val storage: io.yamsergey.dta.daemon.network.NetworkStorage = io.yamsergey.dta.daemon.network.NetworkStorage.inMemory(),
    /** D-179: where an export's bodies are held for a moment: the daemon's home, not java.io.tmpdir. */
    private val scratch: io.yamsergey.dta.client.DtaScratch = io.yamsergey.dta.client.DtaHome.resolve().scratch,
    /** 077 A4: each client's last capture; the server notes keys and drops them with their client. */
    val captures: io.yamsergey.dta.daemon.layout.ClientCaptures = io.yamsergey.dta.daemon.layout.ClientCaptures(),
    /** 079: how often a live read in flight asks whether Android froze the app meanwhile. */
    private val pausedPollMs: Long = 1_000,
) {
    /** What one handler sees: resolved target and validated params. */
    private class Call(val serial: String?, val pkg: String?, val params: JsonObject, val kind: ClientKind? = null, val redact: Boolean = false, val key: ClientKey? = null) {
        /** The plugin and the CLI draw values as text: they are told which places of one hold a function (D-378). */
        val drawsValues: Boolean get() = kind == ClientKind.IDE || kind == ClientKind.CLI
        /** Who asks, as a record of changes names them (feature 055). */
        val client: String? get() = kind?.let { who(it) }
        val device: String get() = serial!!
        val app: String get() = pkg!!

        /** 077 R11: the call's `form`, else the default of the connection's kind (MCP concise; the command line and the plugin detailed). */
        val form: String get() = string("form") ?: io.yamsergey.dta.protocol.answers.AnswerForm.defaultFor(kind)

        fun string(name: String): String? = (params[name] as? JsonPrimitive)?.content
        fun bool(name: String): Boolean = (params[name] as? JsonPrimitive)?.booleanOrNull ?: false
        fun boolOrNull(name: String): Boolean? = (params[name] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.content.toBooleanStrictOrNull() }
        fun long(name: String): Long? = (params[name] as? JsonPrimitive)?.longOrNull
        fun strings(name: String): List<String>? = (params[name] as? JsonArray)?.map { (it as JsonPrimitive).content }
        fun required(name: String): String = string(name) ?: throw InvalidParamsException("missing required parameter '$name'")

        /** The operation's own params, for a sidekick method that takes them as they are (027). */
        /** The agent server's kinds (and an unknown one) have a bound; the plugin and the command line do not. */
        /** The words a statement for this caller uses (D-305): an agent's tools and parameters, or the command line's commands and flags. */
        val syntax: io.yamsergey.dta.protocol.answers.Syntax get() = io.yamsergey.dta.protocol.answers.Syntax.of(kind)
        val bounded: Boolean get() = kind == ClientKind.MCP || kind == ClientKind.MCP_HTTP || kind == null

        fun forward(): JsonObject = JsonObject(params.filterKeys { it != "device" && it != "app" && it != "output" && it != "form" && it != "fields" })
    }

    private val handlers: Map<String, suspend (Call) -> JsonElement> = mapOf(
        "devices.list" to { _ -> encode(ListSerializer(DeviceInfo.serializer()), ops.devices()) },
        "apps.list" to { c -> encode(AppList.serializer(), ops.apps(c.device)) },
        "agents.redaction" to { _ -> buildJsonObject { put("redaction", agents.redaction) } },
        "agents.redaction.set" to { c ->
            if (c.kind != ClientKind.IDE) throw ClientException(ClientErrorCodes.NOT_AVAILABLE, AGENTS_SETTING_TEXT)
            agents.setRedaction(c.bool("redaction"))
            buildJsonObject { put("redaction", agents.redaction) }
        },
        "network.storage" to { _ -> encode(io.yamsergey.dta.protocol.network.NetworkStorageStatus.serializer(), storage.status()) },
        "network.storage.set" to { c ->
            if (c.kind != ClientKind.IDE) throw ClientException(ClientErrorCodes.NOT_AVAILABLE, STORAGE_SETTING_TEXT)
            encode(io.yamsergey.dta.protocol.network.NetworkStorageStatus.serializer(), storage.set(c.bool("keepOnDisk")))
        },
        "capability.report" to { c -> encode(IdentityReport.serializer(), ops.capabilityReport(c.device, c.app)) },
        "layout.tree" to { c -> layoutTree(c) },
        "network.list" to { c -> pagedRows(c, "network.list", query(c.params, c.redact), NetworkPage.serializer(), { q -> ops.network(c.device, c.app, q, c.string("view")) }, { it.next }) },
        "network.search" to { c -> pagedRows(c, "network.search", query(c.params, c.redact), io.yamsergey.dta.protocol.network.SearchPage.serializer(), { q -> ops.networkSearch(c.device, c.app, q, c.string("view")) }, { it.next }) },
        "network.entry" to { c ->
            val detail = encode(NetworkEntryDetail.serializer(), ops.networkEntry(c.device, c.app, c.required("id"), c.redact)) as JsonObject
            val part = c.string("part")
            if (part != null) {
                try { io.yamsergey.dta.daemon.answers.ValueWindows.headerWindow(detail, part, c.long("offset")?.toInt() ?: 0, c.long("limit")?.toInt(), c.required("id")) }
                catch (e: IllegalArgumentException) { invalid(e.message ?: "part $part cannot be read") }
            } else detail
        },
        "network.body" to { c -> encode(BodyResult.serializer(), body(c)) },
        "network.clear" to { c -> encode(ClearResult.serializer(), ops.networkClear(c.device, c.app)) },
        "network.history" to { c -> encode(io.yamsergey.dta.protocol.network.HistorySummary.serializer(), ops.networkHistory(c.device, c.app)) },
        "network.history.set" to { c ->
            fun size(name: String): Long? = c.string(name)?.let {
                try { io.yamsergey.dta.protocol.network.HistoryDefaults.parseSize(it) } catch (e: IllegalArgumentException) { invalid(e.message ?: "not a size") }
            }
            val keep = size("keep")
            val warn = size("warn")
            if (keep == null && warn == null) invalid("name keep, warn or both")
            encode(io.yamsergey.dta.protocol.network.HistorySettings.serializer(), ops.networkHistorySet(c.device, c.app, keep, warn))
        },
        "network.export" to { c -> encode(io.yamsergey.dta.protocol.network.NetworkExportResult.serializer(), export(c)) },
        "network.script.set" to { c -> scriptAnswer(c, ops.networkScriptSet(c.device, c.app, runnableSource(c), scriptName(c), scriptOrigin(c) ?: ScriptOrigin.USER, c.string("id"))) },
        "network.script.list" to { c -> scriptList(c, ops.networkScriptList(c.device, c.app)) },
        "network.script.status" to { c -> scriptAnswer(c, ops.networkScriptStatus(c.device, c.app, c.required("id"))) },
        "network.script.enable" to { c -> scriptAnswer(c, ops.networkScriptEnable(c.device, c.app, c.required("id"), on = !c.bool("off"))) },
        "network.script.remove" to { c -> buildJsonObject { put("removed", ops.networkScriptRemove(c.device, c.app, c.required("id"))) } },
        "network.script.clear" to { c -> buildJsonObject { put("removed", ops.networkScriptClear(c.device, c.app, scriptOrigin(c))) } },
        "network.script.logs" to { c ->
            io.yamsergey.dta.daemon.answers.RowFields.check(c.strings("fields"), SCRIPT_LOG_FIELDS, "a log line")
            io.yamsergey.dta.daemon.answers.RowFields.pick(scriptLogs(c, ops.networkScriptLogs(c.device, c.app, c.long("since") ?: 0, c.string("id"))), "lines", c.strings("fields"), SCRIPT_LOG_FIELDS, setOf("seq"), "a log line")
        },
        "network.ws.push" to { c ->
            encode(io.yamsergey.dta.protocol.network.WsPushResult.serializer(), ops.networkWsPush(c.device, c.app, c.string("connection"), c.string("text"), c.string("base64"), c.long("waitMs")))
        },
        "network.schema.add" to { c -> encode(SchemaSet.serializer(), ops.networkSchemaAdd(c.app, c.required("name"), schemaInput(c))) },
        "network.schema.sync" to { c -> encode(SyncResult.serializer(), schemaSync(c)) },
        "network.schema.list" to { c -> encode(ListSerializer(SchemaSet.serializer()), ops.networkSchemas(c.app)) },
        "network.schema.remove" to { c ->
            val name = c.required("name")
            if (ops.networkSchemas(c.app).none { it.name == name }) notFound("schema set", name)
            buildJsonObject { put("removed", name); put("brokenMappings", encode(ListSerializer(BodyMapping.serializer()), ops.networkSchemaRemove(c.app, name))) }
        },
        "network.mapping.add" to { c -> encode(BodyMapping.serializer(), ops.networkMappingAdd(c.app, mapping(c))) },
        "network.format.add" to { c -> encode(io.yamsergey.dta.protocol.network.FormatRule.serializer(), ops.networkFormatAdd(c.app, formatRule(c))) },
        "network.format.test" to { c -> encode(io.yamsergey.dta.protocol.network.FormatTestResult.serializer(), ops.networkFormatTest(c.device, c.app, formatRule(c), c.string("connection"))) },
        "network.format.list" to { c -> encode(ListSerializer(io.yamsergey.dta.protocol.network.FormatRule.serializer()), ops.networkFormats(c.app)) },
        "network.format.remove" to { c ->
            val id = c.required("id")
            if (!ops.networkFormatRemove(c.app, id)) notFound("format rule", id)
            buildJsonObject { put("removed", id) }
        },
        "network.filters.list" to { c -> encode(io.yamsergey.dta.protocol.network.SavedFilters.serializer(), ops.networkFilters(c.app)) },
        "network.filters.add" to { c -> encode(io.yamsergey.dta.protocol.network.SavedFilters.serializer(), ops.networkFiltersAdd(c.app, c.required("words"))) },
        "network.filters.remove" to { c ->
            val word = c.required("word")
            if (!ops.networkFiltersRemove(c.app, word)) notFound("saved filter", word)
            encode(io.yamsergey.dta.protocol.network.SavedFilters.serializer(), ops.networkFilters(c.app))
        },
        "timeline.events" to { c -> timelineEvents(c) },
        "timeline.hidden" to { c ->
            encode(io.yamsergey.dta.protocol.timeline.TimelineHidden.serializer(), ops.timelineHidden(c.device, c.app, c.bool("ignoreSavedFilters")))
        },
        "timeline.causes" to { c ->
            val direction = when (c.string("direction")) {
                null, "causes" -> io.yamsergey.dta.protocol.timeline.ChainDirection.CAUSES
                "effects" -> io.yamsergey.dta.protocol.timeline.ChainDirection.EFFECTS
                else -> invalid("direction must be causes or effects")
            }
            c.string("part")?.let { return@to timelinePart(c, it, "timeline.causes") }
            try {
                encode(
                    io.yamsergey.dta.protocol.timeline.CauseChain.serializer(),
                    ops.timelineCauses(c.device, c.app, c.required("event"), direction, c.long("depth")?.toInt() ?: 8, c.bool("inferred"), c.bool("ignoreSavedFilters"))
                        .let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.chain(it) else it },
                ).let { if (c.bounded && c.params["output"] == null) io.yamsergey.dta.daemon.answers.ValueWindows.events(it as JsonObject, "timeline.causes", "root", "nodes") else it }
            } catch (e: io.yamsergey.dta.daemon.timeline.CauseGraph.UnknownEvent) {
                throw ClientException(ClientErrorCodes.NOT_FOUND, e.message ?: "No event '${e.id}'", buildJsonObject { put("what", "event"); put("id", e.id) })
            }
        },
        "timeline.sequence" to { c -> timelineSequence(c) },
        "timeline.flow.start" to { c -> encode(io.yamsergey.dta.protocol.timeline.FlowStarted.serializer(), ops.timelineFlowStart(c.device, c.app, c.string("name"))) },
        "timeline.flow.end" to { c -> encode(io.yamsergey.dta.protocol.timeline.Flow.serializer(), ops.timelineFlowEnd(c.device, c.app)) },
        "timeline.flow.list" to { c -> encode(io.yamsergey.dta.protocol.timeline.FlowList.serializer(), ops.timelineFlowList(c.device, c.app)) },
        "timeline.flow.rename" to { c ->
            val flow = c.required("flow")
            knownFlow(flow) { encode(io.yamsergey.dta.protocol.timeline.Flow.serializer(), ops.timelineFlowRename(c.device, c.app, flow, c.required("name"))) }
        },
        "timeline.flow.remove" to { c ->
            val flow = c.required("flow")
            knownFlow(flow) { buildJsonObject { put("removed", ops.timelineFlowRemove(c.device, c.app, flow).id) } }
        },
        "timeline.enabled" to { c -> encode(io.yamsergey.dta.protocol.timeline.TimelineSwitch.serializer(), ops.timelineEnabled(c.device, c.app, when (c.string("set")) { null -> null; "on" -> true; "off" -> false; else -> invalid("set is on or off") })) },
        "web.capture" to { c ->
            val (webview, tabs) = when (c.string("set")) {
                null -> null to null
                "webview-on" -> true to null
                "webview-off" -> false to null
                "tabs-on" -> null to true
                "tabs-off" -> null to false
                else -> invalid("set is webview-on, webview-off, tabs-on or tabs-off")
            }
            encode(io.yamsergey.dta.protocol.web.WebSwitch.serializer(), ops.webCapture(c.device, c.app, webview, tabs))
        },
        "web.status" to { c -> encode(io.yamsergey.dta.protocol.web.WebStatus.serializer(), ops.webStatus(c.device, c.app)) },
        "web.reload" to { c ->
            val page = c.required("page")
            if (!ops.webReload(c.device, c.app, page)) invalid("no followed page $page: see web.status")
            buildJsonObject { put("reloaded", page) }
        },
        "layout.selection" to { c -> encode(io.yamsergey.dta.protocol.layout.LayoutSelection.serializer(), ops.layoutSelection(c.device, c.app, c.bool("fresh"))) },
        "layout.select" to { c ->
            val ids = c.strings("ids").orEmpty().map { it.removePrefix("#").toLongOrNull() ?: invalid("ids are node numbers; was '$it'") }
            val elements = c.string("elements")?.let {
                DtaJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(io.yamsergey.dta.protocol.layout.SelectedElement.serializer()), it)
            }.orEmpty()
            // D-236 (077 FR-013): ids an agent selects are those of its own last capture, not the shared latest one that the plugin's refresh replaces.
            val own = if (ids.isEmpty() || c.kind == ClientKind.IDE) null else ownElements(c, c.key!!, ids)
            encode(io.yamsergey.dta.protocol.layout.LayoutSelection.serializer(), ops.layoutSelect(c.device, c.app, c.string("mode") ?: "set", if (own != null) emptyList() else ids, c.string("at"), elements + own.orEmpty(), c.client ?: "client"))
        },
        "web.devtools" to { c -> encode(io.yamsergey.dta.protocol.web.WebDevtools.serializer(), ops.webDevtools(c.device, c.app)) },
        "state.current" to { c -> encode(io.yamsergey.dta.protocol.timeline.CurrentState.serializer(), ops.stateCurrent(c.device, c.app).let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.current(it) else it }) },
        "state.graph" to { c ->
            encode(io.yamsergey.dta.protocol.timeline.StateGraph.serializer(), ops.stateGraph(c.device, c.app, c.strings("facets"), c.long("minHoldMs") ?: 0, c.bool("inferred")).let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.graph(it) else it })
        },
        "state.path" to { c ->
            encode(io.yamsergey.dta.protocol.timeline.StatePath.serializer(), ops.statePath(c.device, c.app, c.required("from"), c.string("to"), c.strings("facets")).let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.path(it) else it })
        },
        "links.list" to { c -> pagedRows(c, "links.list", linksQuery(c.params, c.redact), NetworkPage.serializer(), { q -> ops.network(c.device, c.app, q) }, { it.next }) },
        "links.entry" to { c -> encode(NetworkEntryDetail.serializer(), ops.networkEntry(c.device, c.app, c.required("id"), c.redact)) },
        "links.open" to { c ->
            try {
                encode(io.yamsergey.dta.protocol.network.LinkOpenResult.serializer(), ops.linksOpen(c.device, c.required("uri"), c.string("package"), c.bool("only")))
            } catch (e: IllegalArgumentException) {
                invalid(e.message ?: "invalid URI")
            }
        },
        "links.verification" to { c -> encode(io.yamsergey.dta.protocol.network.AppLinksState.serializer(), ops.linksVerification(c.device, c.app)) },
        "archive.list" to { _ -> encode(ArchiveListing.serializer(), ops.archiveList()) },
        "archive.delete" to { c ->
            // Feature 066: closedBeforeMs with packageName deletes only that app's history closed before then.
            val before = c.long("closedBeforeMs")
            val targets = listOfNotNull(
                c.string("epoch")?.let { DeleteTarget.Epoch(it) },
                c.long("installation")?.let { DeleteTarget.Installation(it) },
                c.string("packageName")?.takeIf { before == null }?.let { DeleteTarget.Package(it) },
                before?.let { DeleteTarget.ClosedBefore(it, c.string("packageName"), diskOnly = c.string("store") == "disk") },
            )
            if (targets.size != 1) invalid("name exactly one of epoch, installation, packageName or closedBeforeMs")
            if (c.string("store") != null && (c.string("store") != "disk" || before == null)) invalid("store: disk goes with closedBeforeMs")
            try {
                encode(ArchiveDeletion.serializer(), ops.archiveDelete(targets.single(), c.bool("confirm")))
            } catch (e: LiveEpochException) {
                invalid(e.message ?: "the live history is not deleted here")
            }
        },
        // Feature 027: the app's stores.
        "data.list" to { c -> encode(io.yamsergey.dta.protocol.data.StoreList.serializer(), ops.data(c.device, c.app).list()) },
        "data.db.schema" to { c -> encode(io.yamsergey.dta.protocol.data.DbSchema.serializer(), ops.data(c.device, c.app).schema(c.forward())) },
        "data.db.query" to { c -> dbQuery(c) },
        "data.db.exec" to { c -> encode(io.yamsergey.dta.daemon.data.DbExecOutcome.serializer(), ops.data(c.device, c.app).exec(c.forward())) },
        "data.prefs.read" to { c ->
            val page = ops.data(c.device, c.app).prefsRead(c.forward())
            if (c.redact) io.yamsergey.dta.protocol.data.ValueRedaction.prefs(page).let { (m, i) -> withRedaction(encode(io.yamsergey.dta.protocol.data.PrefsContent.serializer(), m), i) }
            else encode(io.yamsergey.dta.protocol.data.PrefsContent.serializer(), page)
        },
        "data.prefs.set" to { c -> encode(io.yamsergey.dta.protocol.data.DataWriteResult.serializer(), ops.data(c.device, c.app).prefsSet(c.forward())) },
        "data.prefs.remove" to { c -> encode(io.yamsergey.dta.protocol.data.DataWriteResult.serializer(), ops.data(c.device, c.app).prefsRemove(c.forward())) },
        "data.proto.read" to { c ->
            val proto = ops.data(c.device, c.app).protoRead(c.required("store"), c.string("type"))
            if (c.redact) io.yamsergey.dta.protocol.data.ValueRedaction.proto(proto).let { (m, i) -> withRedaction(encode(io.yamsergey.dta.protocol.data.ProtoContent.serializer(), m), i) }
            else {
                // 077 G1: the raw bytes are the answer's other copy of the message: they stay in the file target, not in an agent's overview.
                val shown = if (c.params["output"] == null && (c.form == AnswerForm.CONCISE || c.bounded) && proto.base64.length > 2048)
                    proto.copy(base64 = "", decodeNote = (proto.decodeNote?.let { "$it; " } ?: "") + "the raw bytes (${proto.sizeBytes}, base64) are not shown here: ${c.syntax.file} has them")
                else proto
                encode(io.yamsergey.dta.protocol.data.ProtoContent.serializer(), shown)
            }
        },
        "data.proto.write" to { c ->
            encode(io.yamsergey.dta.protocol.data.DataWriteResult.serializer(), ops.data(c.device, c.app).protoWrite(c.required("store"), c.required("type"), c.required("json")))
        },
        "data.files.list" to { c -> encode(io.yamsergey.dta.protocol.data.FileListing.serializer(), ops.data(c.device, c.app).filesList(c.forward())) },
        "data.files.read" to { c -> filesRead(c) },
        "data.files.write" to { c ->
            encode(io.yamsergey.dta.protocol.data.DataWriteResult.serializer(), ops.data(c.device, c.app).filesWrite(c.required("path"), c.string("text"), c.string("base64"), c.string("input")))
        },
        "data.files.mkdir" to { c -> encode(io.yamsergey.dta.protocol.data.DataWriteResult.serializer(), ops.data(c.device, c.app).mkdir(c.required("path"))) },
        "data.files.delete" to { c -> encode(io.yamsergey.dta.protocol.data.DataWriteResult.serializer(), ops.data(c.device, c.app).delete(c.required("path"))) },
        // Feature 028: the running process.
        "runtime.activities" to { c -> rtMasked(c, "runtime_activities", io.yamsergey.dta.protocol.data.RuntimeActivities.serializer(), io.yamsergey.dta.protocol.data.ValueRedaction::activities) },
        "runtime.navigation" to { c -> rtMasked(c, "runtime_navigation", io.yamsergey.dta.protocol.data.NavigationState.serializer(), io.yamsergey.dta.protocol.data.ValueRedaction::navigation) },
        "runtime.navigate" to { c ->
            if (c.string("route") == null && c.string("uri") == null) invalid("give a route or uri")
            rt(c, "runtime_navigate", io.yamsergey.dta.protocol.data.DataWriteResult.serializer())
        },
        "runtime.back" to { c -> rt(c, "runtime_back", io.yamsergey.dta.protocol.data.DataWriteResult.serializer()) },
        "runtime.viewmodels" to { c -> viewModels(c) },
        "runtime.viewmodel" to { c ->
            // D-290: the form the call named (not the connection's default) says whether an opened ViewModel's properties come with their values.
            rtMasked(c, "runtime_viewmodel", io.yamsergey.dta.protocol.data.ViewModelPart.serializer(), io.yamsergey.dta.protocol.data.ValueRedaction::viewModelPart, JsonObject(c.forward() + (c.params["form"]?.let { mapOf("form" to it) } ?: emptyMap())))
        },
        "runtime.vm.set" to { c -> rt(c, "runtime_vm_set", io.yamsergey.dta.protocol.data.DataWriteResult.serializer()) },
        "runtime.saved.set" to { c -> rt(c, "runtime_saved_set", io.yamsergey.dta.protocol.data.DataWriteResult.serializer()) },
        "runtime.memory" to { c -> rt(c, "runtime_memory", io.yamsergey.dta.protocol.data.MemoryState.serializer()) },
        "runtime.threads" to { c -> rt(c, "runtime_threads", io.yamsergey.dta.protocol.data.ThreadList.serializer()) },
        "runtime.di" to { c -> di(c) },
        "runtime.functions" to { c -> rt(c, "runtime_functions", io.yamsergey.dta.protocol.data.FunctionList.serializer()) },
        "runtime.heap.snapshot" to { c ->
            encode(io.yamsergey.dta.protocol.data.HeapSnapshotAnswer.serializer(), heapArgs { heap.snapshot(c.app, heapSidekick(c), c.string("name"), c.bool("gc"), c.string("maxPause")?.let { io.yamsergey.dta.protocol.data.HeapLimits.parseDurationMs(it) }) })
        },
        "runtime.heap.snapshots" to { c -> encode(io.yamsergey.dta.protocol.data.HeapListAnswer.serializer(), heap.list(c.app, heapSidekick(c))) },
        "runtime.heap.compare" to { c ->
            encode(
                io.yamsergey.dta.protocol.data.HeapCompareAnswer.serializer(),
                heapArgs { heap.compare(c.app, c.required("a"), c.required("b"), c.string("origin"), c.string("package"), c.long("top")?.toInt(), heapSidekick(c)) },
            )
        },
        "runtime.heap.instances" to { c -> heapInstances(c) },
        "runtime.heap.fields" to { c ->
            // Feature 072: who is redacted is the connection's kind and the agents' setting (c.redact), never the call.
            encode(io.yamsergey.dta.protocol.data.HeapFieldsAnswer.serializer(), heapArgs { heap.fields(c.app, heapSidekick(c), c.long("instance") ?: invalid("give instance"), c.bool("values"), c.redact, c.long("offset")?.toInt() ?: 0, c.long("limit")?.toInt(), c.bool("internals")) })
        },
        "runtime.invoke" to { c -> rt(c, "runtime_invoke", io.yamsergey.dta.protocol.data.InvokeResult.serializer()) },
        "network.mapping.list" to { c -> encode(ListSerializer(BodyMapping.serializer()), ops.networkMappings(c.app)) },
        "network.mapping.remove" to { c ->
            val id = c.required("id")
            if (!ops.networkMappingRemove(c.app, id)) notFound("mapping", id)
            buildJsonObject { put("removed", id) }
        },
    )

    /**
     * 079: a live read of the app (layout, runtime) that hangs because Android froze the app meanwhile ends at once with the paused
     * sentence, not by the request timeout: while it runs the device scan is asked every [pausedPollMs].
     */
    private suspend fun <T> livePausedGuard(method: String, r: Selector.Resolution, read: suspend () -> T): T {
        val serial = r.serial
        val pkg = r.pkg
        if (serial == null || pkg == null || !(method.startsWith("layout.") || method.startsWith("runtime.") || method.startsWith("data."))) return read()
        return kotlinx.coroutines.coroutineScope {
            val work = async { read() }
            val froze = async {
                while (!runCatching { ops.isPaused(serial, pkg) }.getOrDefault(false)) delay(pausedPollMs)
                true
            }
            try {
                kotlinx.coroutines.selects.select<T> {
                    work.onAwait { it }
                    froze.onAwait { throw io.yamsergey.dta.daemon.adb.AppPausedException(pkg) }
                }
            } finally {
                work.cancel(); froze.cancel()
            }
        }
    }

    /** Operation names this dispatcher serves (the server owns the rest: status, stop, watch). */
    val handled: Set<String> get() = handlers.keys

    /** [client]: who asks (the hello's kind); none is treated as an agent. */
    suspend fun dispatch(method: String, params: JsonObject?, client: ClientKind? = null, key: ClientKey? = null): Selected {
        val spec = Catalog.find(method)
        val handler = handlers[method]
        if (spec == null || handler == null) {
            throw ClientException(ErrorCodes.METHOD_NOT_FOUND, "Unknown operation '$method'")
        }
        val all = params ?: JsonObject(emptyMap())
        val device = (all["device"] as? JsonPrimitive)?.content
        val app = (all["app"] as? JsonPrimitive)?.content
        val own = JsonObject(all - "device" - "app")
        try {
            validate(spec, own)
        } catch (e: InvalidParamsException) {
            throw translate(e, app)
        }
        val resolution = selector.resolve(spec.scope, device, app)
        // Feature 072: the connection decides, never the call. The plugin's own views are never redacted; every other kind (and an unknown one) follows the agents' setting.
        val agent = client != ClientKind.IDE
        val redact = agents.redactsFor(client)
        val result = try {
            val call = Call(resolution.serial, resolution.pkg, own, client, redact, key ?: ClientKey.of(client, "direct", null))
            shape(method, call, livePausedGuard(method, resolution) { handler(call) })
        } catch (e: kotlinx.coroutines.CancellationException) {
            // D-114 (071 FR-008): a cancelled call is the server's to answer (CANCELLED); only a superseded view has its own code.
            throw if (e is io.yamsergey.dta.daemon.network.HostIndex.SupersededException) translate(e, resolution.pkg) else e
        } catch (e: Exception) {
            // 079: a link closed by a freeze, or a read that timed out on a frozen app, is the app being paused.
            val frozen = (e is io.yamsergey.dta.daemon.connection.ConnectionLostException || e is io.yamsergey.dta.daemon.connection.RequestTimeoutException) &&
                resolution.serial != null && resolution.pkg != null && runCatching { ops.isPaused(resolution.serial, resolution.pkg) }.getOrDefault(false)
            throw translate(if (frozen) io.yamsergey.dta.daemon.adb.AppPausedException(resolution.pkg!!) else e, resolution.pkg)
        }
        return Selected(resolution.statement, if (agent && method in REDACTING) statedForAgents(result, redact) else result)
    }

    /**
     * 077 G1 (FR-001, FR-011): the answers that can hold a long list. `output` writes the whole answer as JSON Lines; an agent's concise
     * read gets what fits the budget and a statement of what is left out and how to read it ([AnswerFit]); detailed is whole.
     */
    private fun shape(method: String, c: Call, answer: JsonElement): JsonElement {
        // D-290: advice to filter is not given to a call that has the filter.
        val spec = (FITS[method] ?: return answer).let { if (method == "runtime.viewmodels" && c.params["filter"] != null) it.narrowedBy(null) else it }
        val nested = NESTED[method].orEmpty()
        val obj = (answer as? JsonObject ?: return answer).let { if (method == "runtime.viewmodel") itemsStatedHere(toldFor(it, c), c) else it }.let { windowed(method, c, it) }.let { a -> if (method == "runtime.viewmodel") insideProperties(method, c, a) else a }.let { a -> nested.fold(a) { acc, n -> io.yamsergey.dta.daemon.answers.NestedList.lift(acc, n.first, n.second, n.third) } }
        return shapeLifted(method, c, obj, spec).let { r -> if (r is JsonObject && method == "runtime.viewmodels") insideProperties(method, c, r) else r }.let { r -> if (r is JsonObject) nested.fold(r) { acc, n -> io.yamsergey.dta.daemon.answers.NestedList.lower(acc, n.first, n.second, n.third) } else r }
    }

    /**
     * D-290: a property's own list over the budget (one property alone is larger than the answer may be) is cut inside the property, with its
     * statement and one cursor: the fit leaves the first item whole, this cuts what is in it.
     */
    private fun insideProperties(method: String, c: Call, r: JsonObject): JsonObject {
        if (method != "runtime.viewmodel" && method != "runtime.viewmodels") return r
        val budget = when {
            c.params["output"] != null -> return r
            c.form == io.yamsergey.dta.protocol.answers.AnswerForm.CONCISE -> io.yamsergey.dta.protocol.answers.AnswerFit.BUDGET
            c.bounded -> io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET
            else -> return r
        }
        val cut = io.yamsergey.dta.daemon.answers.PropertyCut.fitInside(r, budget)
        return if (cut === r) r else toldFor(cut, c)
    }

    /**
     * D-305: the app words how to read an opened part on in the agent's syntax (it does not know who asked). The daemon words it from
     * the structured statement, `omitted` and the part, in the syntax of the caller.
     */
    private fun partHow(a: JsonObject, c: Call): JsonObject {
        if ((a["how"] as? JsonPrimitive)?.takeIf { it.isString } == null) return a
        val part = (a["part"] as? JsonPrimitive)?.content ?: return a
        val omitted = (a["omitted"] as? JsonArray)?.map { DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.answers.OmittedItem.serializer(), it) }.orEmpty()
        val s = c.syntax
        val limit = c.long("limit")?.toString()
        fun read(next: Int) = s.command("runtime.viewmodel", *listOfNotNull("part" to part, "offset" to next.toString(), limit?.let { "limit" to it }).toTypedArray())
        // A list cut inside an item names its own part and is worded from it; this words the answer's own rest.
        val text = omitted.filter { o -> o.part == null || o.part == (a["part"] as? JsonPrimitive)?.content }.firstNotNullOfOrNull { o ->
            when (o.kind) {
                io.yamsergey.dta.protocol.answers.OmittedItem.ITEMS -> o.next?.toIntOrNull()?.let { "next page: ${read(it)}" }
                io.yamsergey.dta.protocol.answers.OmittedItem.VALUE -> {
                    val shown = (a["value"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.length ?: return@firstNotNullOfOrNull null
                    "next window: ${read(((a["offset"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0) + shown)}"
                }
                else -> null
            }
        } ?: return a
        return JsonObject(a + ("how" to JsonPrimitive(text)))
    }

    /** D-270: how to read on a cut list in a property of an opened ViewModel, in the syntax of the connection that asked. */
    private fun toldFor(a0: JsonObject, c: Call): JsonObject {
        val a = partHow(a0, c)
        fun told(ch: JsonElement): JsonElement {
            val o = ch as? JsonObject ?: return ch
            val omitted = (o["omitted"] as? JsonArray)?.map { DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.answers.OmittedItem.serializer(), it) }
            return if (omitted.isNullOrEmpty() || omitted.any { it.part == null }) o else JsonObject(o + ("how" to JsonPrimitive(io.yamsergey.dta.protocol.data.ViewModelHow.text(c.kind, omitted))))
        }
        var out = a
        (a["children"] as? JsonArray)?.let { cs -> out = JsonObject(out + ("children" to JsonArray(cs.map(::told)))) }
        (a["viewModels"] as? JsonArray)?.let { vms ->
            out = JsonObject(out + ("viewModels" to JsonArray(vms.map { vm ->
                val o = vm as? JsonObject ?: return@map vm
                val props = o["properties"] as? JsonArray ?: return@map vm
                JsonObject(o + ("properties" to JsonArray(props.map(::told))))
            })))
        }
        return out
    }

    /**
     * D-290: a page of a list part states what is left once, here (the fit knows what it cut and where the page ends): the app's own
     * statement of the page's rest (`items`, with its next offset) would give a second cursor, past what the fit cut. The lists cut
     * inside the page's items (named by their own part) stay: nothing else states them.
     */
    private fun itemsStatedHere(a: JsonObject, c: Call): JsonObject {
        if ((a["children"] as? JsonArray).isNullOrEmpty()) return a
        fun isItems(o: JsonElement) = ((o as? JsonObject)?.get("kind") as? JsonPrimitive)?.content == "items"
        val all = (a["omitted"] as? JsonArray).orEmpty()
        val own = (a["part"] as? JsonPrimitive)?.content
        val inside = all.filter { isItems(it) && ((it as JsonObject)["part"] as? JsonPrimitive)?.content.let { p -> p != null && p != own } }
        val others = all.filterNot(::isItems)
        if (others.isEmpty() && inside.isEmpty()) return JsonObject(a - "omitted" - "how")
        val how = if (inside.isEmpty()) a["how"] ?: JsonPrimitive("") else JsonPrimitive(io.yamsergey.dta.protocol.data.ViewModelHow.text(
            c.kind, inside.map { DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.answers.OmittedItem.serializer(), it) },
        ))
        return JsonObject(a + ("omitted" to JsonArray(others + inside)) + ("how" to how))
    }

    /** D-268: for an agent, one value over the budget (a header, a string field) is a window inside its item. */
    private fun windowed(method: String, c: Call, a: JsonObject): JsonObject {
        if (!c.bounded || c.params["output"] != null) return a
        return when (method) {
            "network.entry" -> if (c.string("part") != null) a else io.yamsergey.dta.daemon.answers.ValueWindows.entryHeaders(a, c.required("id"))
            "runtime.viewmodel" -> io.yamsergey.dta.daemon.answers.ValueWindows.viewModelPart(a)
            else -> a
        }
    }

    private fun shapeLifted(method: String, c: Call, obj: JsonObject, spec: io.yamsergey.dta.protocol.answers.AnswerFit.Spec): JsonElement {
        if (c.params["output"] != null) {
            if (spec.ownFile) return obj
            val header = buildJsonObject { put("op", method); put("device", c.device); put("app", c.app); put("time", java.time.Instant.now().toString()) }
            val target = try {
                io.yamsergey.dta.daemon.answers.AnswerFitFile.write(answerFiles, c.string("output"), method, header, obj, spec)
            } catch (e: IllegalArgumentException) { invalid(e.message ?: "the file cannot be written") }
            return io.yamsergey.dta.protocol.answers.AnswerFit.fileAnswer(target, obj, spec)
        }
        // D-244, D-237: a detailed answer to an agent that does not fit the bound is fitted too; the bound is a net nothing falls into.
        return when {
            c.form == io.yamsergey.dta.protocol.answers.AnswerForm.CONCISE -> io.yamsergey.dta.protocol.answers.AnswerFit.fit(method, obj, spec, syntax = c.syntax)
            c.bounded -> io.yamsergey.dta.protocol.answers.AnswerFit.fit(method, obj, spec, io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET, c.syntax)
            // The command line and the plugin get no cut for the budget, but what the handler's own limit left out is still stated (X).
            spec.beyond != null -> io.yamsergey.dta.protocol.answers.AnswerFit.fit(method, obj, spec, Int.MAX_VALUE, c.syntax)
            else -> obj
        }
    }

    /** An answer to an agent kind says whether redaction was applied: what masked it, or that the setting is off (FR-004). */
    private fun statedForAgents(result: JsonElement, redacted: Boolean): JsonElement {
        if (result !is JsonObject) return result
        val said = result["redaction"] as? JsonObject
        val statement = if (said != null) JsonObject(said + ("forAgents" to JsonPrimitive(true)))
        else buildJsonObject { put("applied", redacted); put("forAgents", true) }
        return JsonObject(result + ("redaction" to statement))
    }

    // --- Params

    private fun validate(spec: OperationSpec, params: JsonObject) {
        params.forEach { (name, value) ->
            val p = spec.param(name) ?: invalid(
                "unknown parameter '$name' for ${spec.name}; valid: ${(spec.params.map { it.name } + scopeParams(spec)).joinToString(", ")}",
            )
            val ok = when (p.type) {
                ParamType.STRING -> value is JsonPrimitive && value.isString
                ParamType.INT, ParamType.LONG -> value is JsonPrimitive && !value.isString && value.longOrNull != null
                ParamType.BOOLEAN -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
                ParamType.ENUM -> value is JsonPrimitive && value.isString && value.content in p.enumValues
                ParamType.STRING_LIST -> value is JsonArray && value.all { it is JsonPrimitive && it.isString }
                ParamType.ENUM_LIST -> value is JsonArray && value.all { it is JsonPrimitive && it.isString && it.content in p.enumValues }
                ParamType.STRING_MAP -> value is JsonObject && value.values.all { it is JsonPrimitive && it.isString }
            }
            if (!ok) {
                val expected = when (p.type) {
                    ParamType.ENUM, ParamType.ENUM_LIST -> "one of ${p.enumValues.joinToString(", ")}"
                    else -> p.type.name.lowercase().replace('_', ' ')
                }
                invalid("parameter '$name' must be $expected, was $value")
            }
        }
        spec.params.filter { it.required && it.name !in params }.forEach { invalid("missing required parameter '${it.name}'") }
    }

    private fun scopeParams(spec: OperationSpec) = when (spec.scope) {
        io.yamsergey.dta.protocol.ops.Scope.NONE -> emptyList()
        io.yamsergey.dta.protocol.ops.Scope.DEVICE -> listOf("device")
        else -> listOf("device", "app")
    }

    /** `links.list` is the app's history filtered to links (feature 012 R1). */
    private fun linksQuery(params: JsonObject, redact: Boolean): NetworkQuery {
        val renamed = JsonObject(params.mapKeys { (k, _) -> if (k == "uri") "url" else k } + ("kinds" to kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("link")) }))
        return query(renamed, redact)
    }

    /** Feature 071: a streamed search's query, read as `network.list` reads its params. */
    internal fun networkQuery(params: JsonObject, redact: Boolean): NetworkQuery = query(params, redact)

    /** The library query of [params]; [redact] is the connection's, never a param. */
    private val answerFiles = io.yamsergey.dta.daemon.files.AnswerFile()

    /**
     * 077 G1: [first] read again with fewer rows when it is over the budget for an agent's concise read, the way the service pages
     * (its cursor stays exact); the answer says how many rows that left out and how to read on. [json] is the answer as JSON.
     */
    private suspend fun <P> fitRead(c: Call, op: String, limit: Int, first: P, read: suspend (Int) -> P, rows: (P) -> Int, json: (P) -> JsonObject, list: String, cursor: (P) -> String?, spec: io.yamsergey.dta.protocol.answers.AnswerFit.Spec): JsonObject {
        val budget = (if (c.form == AnswerForm.CONCISE) io.yamsergey.dta.protocol.answers.AnswerFit.BUDGET else io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET) - io.yamsergey.dta.protocol.answers.AnswerFit.ENVELOPE
        fun bytes(o: JsonObject) = DtaJson.encodeToString(JsonObject.serializer(), o).toByteArray(Charsets.UTF_8).size
        var page = first
        var out = json(first)
        var k = limit
        var tries = 0
        while (bytes(out) > budget && k > 1 && tries++ < 8) {
            k = (k.toLong() * budget * 85 / 100 / bytes(out)).toInt().coerceIn(1, k - 1)
            page = read(k)
            out = json(page)
        }
        val left = rows(first) - rows(page)
        // A reduced page read again states everything after it itself (its own limit); the statement is not made twice.
        return if (left <= 0 || out.containsKey("omitted")) out else io.yamsergey.dta.protocol.answers.AnswerFit.statement(op, out, listOf(io.yamsergey.dta.protocol.answers.AnswerFit.Left(list, left, rows(first), cursor(page))), spec, c.syntax)
    }

    private val eventsSpec = io.yamsergey.dta.protocol.answers.AnswerFit.Spec(listOf("events"), "kinds, sources or sinceMs, a smaller limit, or compact", cursorParam = "since")
    private val sequenceSpec = io.yamsergey.dta.protocol.answers.AnswerFit.Spec(listOf("steps"), "sinceMs, q, kinds or a smaller limit", keepTail = true)

    /** 077: a file target takes the whole range from the cursor, not one page; compact is one line per event; an agent's concise page fits the budget. */
    /** D-280: a long text of an event, read on from [part] (`<event id>/<field path>`) by offset and limit; the event as an agent reads it (masked when the setting is on). */
    private suspend fun timelinePart(c: Call, part: String, op: String): JsonElement {
        val id = part.substringBefore('/')
        val whole = ops.timelineEvents(c.device, c.app, null, null, emptySet(), emptySet(), Int.MAX_VALUE, c.bool("ignoreSavedFilters"), spans = false)
            .let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.page(it) else it }
        val event = whole.events.firstOrNull { it.id == id } ?: throw ClientException(ClientErrorCodes.NOT_FOUND, "No event '$id' (it may have left the kept timeline); read $op again for a current part", buildJsonObject { put("what", "event"); put("id", id) })
        val json = DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.timeline.TimelineEvent.serializer(), event) as JsonObject
        return try { io.yamsergey.dta.daemon.answers.ValueWindows.eventText(json, part, c.long("offset")?.toInt() ?: 0, c.long("limit")?.toInt(), op) } catch (e: IllegalArgumentException) { invalid(e.message ?: "part $part cannot be read") }
    }

    private suspend fun timelineEvents(c: Call): JsonElement {
        c.string("part")?.let { return timelinePart(c, it, "timeline.events") }
        val file = c.string("output")
        val limit = c.long("limit")?.toInt() ?: 100
        suspend fun read(n: Int) = ops.timelineEvents(
            c.device, c.app, c.string("since"), c.long("sinceMs"),
            c.strings("sources").orEmpty().toSet(), c.strings("kinds").orEmpty().toSet(), n,
            c.bool("ignoreSavedFilters"), spans = c.kind != ClientKind.IDE,
        ).let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.page(it) else it }
        val compact = c.bool("compact")
        val fields = c.strings("fields")
        timelineFields(JsonObject(emptyMap()), fields) // an unknown field is refused before anything is read
        // Redaction is done before any line or file is made from the events.
        if (file != null) {
            val whole = ops.timelineEvents(
                c.device, c.app, c.string("since"), c.long("sinceMs"),
                c.strings("sources").orEmpty().toSet(), c.strings("kinds").orEmpty().toSet(), Int.MAX_VALUE,
                c.bool("ignoreSavedFilters"), spans = c.kind != ClientKind.IDE,
            ).let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.page(it) else it }
            return encode(io.yamsergey.dta.protocol.timeline.TimelinePage.serializer(), timelineShaped(whole, compact, file))
        }
        val n = limit.coerceIn(1, 500)
        fun json(p: io.yamsergey.dta.protocol.timeline.TimelinePage) =
            timelineFields(encode(io.yamsergey.dta.protocol.timeline.TimelinePage.serializer(), timelineShaped(p, compact, null)) as JsonObject, fields).let { o0 ->
                val o1 = if (c.bounded) io.yamsergey.dta.daemon.answers.ValueWindows.events(o0, "timeline.events", "events") else o0
                // D-305: the pause gaps the read left out are worded for the caller (the timeline does not know who asked).
                val o = if (p.gapsOmitted.isEmpty()) o1 else JsonObject(o1 + ("how" to JsonPrimitive(io.yamsergey.dta.protocol.answers.Omitted.of(p.gapsOmitted, c.syntax)!!.how)))
                // D-261 (X: no silent cut): a page that stopped at its limit says how many events come after it and where to read on.
                val more = p.moreCount ?: 0
                if (more > 0) io.yamsergey.dta.protocol.answers.AnswerFit.statement("timeline.events", o, listOf(io.yamsergey.dta.protocol.answers.AnswerFit.Left(if (compact) "lines" else "events", more, (if (compact) p.lines?.size ?: 0 else p.events.size) + more, p.next)), eventsSpec, c.syntax) else o
            }
        val first = read(n)
        if (c.form != io.yamsergey.dta.protocol.answers.AnswerForm.CONCISE && !c.bounded) return json(first)
        return fitRead(c, "timeline.events", n, first, ::read, { if (compact) it.lines?.size ?: 0 else it.events.size }, ::json, if (compact) "lines" else "events", { it.next }, eventsSpec)
    }

    /** 077 R13.5: only the chosen fields of each event, and always its `id`; an unknown field is refused naming the ones there are. */
    private fun timelineFields(page: JsonObject, fields: List<String>?): JsonObject = io.yamsergey.dta.daemon.timeline.TimelineFields.events(page, fields)

    private suspend fun timelineSequence(c: Call): JsonElement {
        val file = c.string("output")
        val limit = c.long("limit")?.toInt() ?: io.yamsergey.dta.daemon.timeline.SequenceBuilder.DEFAULT_LIMIT
        if (file == null && limit !in 1..io.yamsergey.dta.daemon.timeline.SequenceBuilder.MAX_LIMIT) invalid("limit must be within 1..${io.yamsergey.dta.daemon.timeline.SequenceBuilder.MAX_LIMIT}, was $limit")
        val flow = c.string("flow")
        val fields = c.strings("fields")
        io.yamsergey.dta.daemon.timeline.TimelineFields.steps(JsonObject(emptyMap()), fields)
        return knownFlow(flow) {
            suspend fun read(n: Int) = ops.timelineSequence(
                c.device, c.app, n, c.string("q"), c.long("sinceMs"), flow, c.bool("ignoreSavedFilters"), c.redact,
                c.strings("kinds").orEmpty().toSet(), spans = c.kind != ClientKind.IDE,
            ).let { p -> if (p.steps.none { !it.boundary }) p.copy(note = nothingMatchedSteps(c, p.total)) else p }
            fun json(p: io.yamsergey.dta.protocol.timeline.SequencePage) =
                io.yamsergey.dta.daemon.timeline.TimelineFields.steps(encode(io.yamsergey.dta.protocol.timeline.SequencePage.serializer(), p) as JsonObject, fields).let { o0 ->
                    val o = if (p.gapsOmitted.isEmpty()) o0 else JsonObject(o0 + ("how" to JsonPrimitive(io.yamsergey.dta.protocol.answers.Omitted.of(p.gapsOmitted, c.syntax)!!.how)))
                    // D-261: the rows the limit cut (the oldest) are stated with their count.
                    val left = p.matched - p.steps.size
                    if (p.file == null && left > 0) io.yamsergey.dta.protocol.answers.AnswerFit.statement("timeline.sequence", o, listOf(io.yamsergey.dta.protocol.answers.AnswerFit.Left("steps", left, p.matched, null)), sequenceSpec, c.syntax) else o
                }
            if (file != null) {
                encode(io.yamsergey.dta.protocol.timeline.SequencePage.serializer(), sequenceToFile(read(Int.MAX_VALUE), file, c))
            } else {
                val first = read(limit)
                if (c.form != io.yamsergey.dta.protocol.answers.AnswerForm.CONCISE && !c.bounded) json(first)
                else fitRead(c, "timeline.sequence", limit, first, ::read, { it.steps.size }, ::json, "steps", { null }, sequenceSpec)
            }
        }
    }

    /** D-233: filters given (kinds, words, a flow, a start) and no step left: what was searched, and that nothing matched. */
    private fun nothingMatchedSteps(c: Call, total: Int): String? {
        return io.yamsergey.dta.protocol.answers.NothingMatched.note(
            c.params.filterKeys { it in setOf("kinds", "q", "flow", "sinceMs") }.let(::JsonObject), c.redact, "among the $total rows read", "${c.syntax.op("timeline.sequence")} without those filters lists every step",
        )
    }

    /** D-233: a network page with no entry, for a call that gave filters: what was searched, and that nothing matched. */
    private fun withNothingMatched(c: Call, page: JsonElement): JsonElement {
        val obj = page as? JsonObject ?: return page
        if ((obj["entries"] as? JsonArray)?.isEmpty() != true) return page
        // D-451: with records of the device not read yet, nothing is known to be absent.
        if ((obj["coverage"] as? JsonObject)?.containsKey("hostLagRecords") == true) return page
        val searched = ((obj["coverage"] as? JsonObject)?.get("searched") as? JsonPrimitive)?.content
        // D-291: the scope (the app's current run, or everything the archive keeps) and the way out are said the same to every connection.
        val scope = io.yamsergey.dta.protocol.answers.NothingMatched.scopeText(c.bool("archive"), c.string("archiveScope"))
        val list = io.yamsergey.dta.protocol.answers.NothingMatched.listKeeping(c.params, c.syntax)
        val note = io.yamsergey.dta.protocol.answers.NothingMatched.note(
            c.params, c.redact, scope + (searched?.let { " ($it entries searched)" } ?: ""),
            if (c.params["q"] != null) "$list without the query lists every entry" else "the same call without those filters lists every entry",
        ) ?: return page
        return JsonObject(obj + ("note" to JsonPrimitive(note)))
    }

    /** 077 T017: the page as one line per event (`compact`), or its whole range written to [file] (an empty path: under the DTA home). */
    private fun timelineShaped(page: io.yamsergey.dta.protocol.timeline.TimelinePage, compact: Boolean, file: String?): io.yamsergey.dta.protocol.timeline.TimelinePage = when {
        file != null -> page.copy(
            events = emptyList(), more = false,
            file = io.yamsergey.dta.daemon.timeline.TimelineOutput(answerFiles).write(file, page.events, compact),
        )
        compact -> page.copy(events = emptyList(), lines = io.yamsergey.dta.daemon.timeline.TimelineCompact.lines(page.events))
        else -> page
    }

    /** 077 FR-006: the sequence's rows as JSON Lines after a header of everything else the page says. */
    private fun sequenceToFile(page: io.yamsergey.dta.protocol.timeline.SequencePage, file: String, c: Call): io.yamsergey.dta.protocol.timeline.SequencePage =
        page.copy(steps = emptyList(), file = io.yamsergey.dta.daemon.timeline.TimelineOutput(answerFiles).writeSequence(file, page, c.device, c.app))

    private fun query(params: JsonObject, redact: Boolean): NetworkQuery {
        val filterKeys = NetworkFilter.serializer().descriptor.let { d -> (0 until d.elementsCount).map { d.getElementName(it) } }
        val archive = (params["archiveScope"] as? JsonPrimitive)?.content?.let { text ->
            try {
                DtaJson.encodeToJsonElement(ArchiveScope.serializer(), ArchiveScope.parse(text))
            } catch (e: IllegalArgumentException) {
                invalid(e.message ?: "invalid archive scope '$text'")
            }
        }
        val raw = buildJsonObject {
            put("filter", JsonObject(params.filterKeys { it in filterKeys }))
            params.filterKeys { it !in filterKeys && it != "archiveScope" }.forEach { (k, v) -> put(k, v) }
            archive?.let { put("archiveScope", it) }
        }
        return NetworkQuery.parse(raw).copy(redact = redact).also { it.resolved() } // a bad query line is refused here, naming each problem
    }

    /**
     * `layout.tree` (077 R4, R5). A capture is the asking client's own: an unfiltered one is kept for it, and `node` opens a
     * subtree of it without taking another. Concise answers (the default over MCP) are an overview; detailed (the plugin,
     * the command line's `--json`) are the whole tree. Chains are always deltas.
     */
    private suspend fun layout(c: Call): LayoutCapture {
        val key = c.key!!
        val packages = c.strings("framePackages")?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }
        val node = c.long("node")
        val depth = c.long("depth")?.toInt()?.also { if (it < 0) invalid("depth is how many levels to return: 0 or more") }
        val filter = LayoutFilter(c.string("text"), c.string("type"), c.string("resourceId"), c.long("rootId"))
        if (node != null) {
            val given = listOf("text", "type", "resourceId", "rootId", "screen", "screenOutput").filter { c.params.containsKey(it) }
            if (given.isNotEmpty()) invalid("node opens a part of your last capture; it does not take ${given.joinToString(", ")} (those search a new capture)")
            return openNode(c, key, node, depth, packages)
        }
        val detail = c.string("detail")?.let { d -> DetailLevel.entries.first { it.name.lowercase() == d } } ?: DetailLevel.SEMANTIC
        val screen = if (c.bool("screen") || c.string("screenOutput") != null) io.yamsergey.dta.daemon.layout.ScreenRequest(c.string("screenOutput")) else null
        // A package filter names library packages too, so the library frames are asked for; the filter keeps what it names.
        val capture = ops.layout(c.device, c.pkg, filter.takeUnless { it.isEmpty }, detail, c.bool("frameworkFrames") || packages != null, screen)
        if (capture.filtersApplied || capture.matches != null) {
            val matched = LayoutOverview.matched(capture, packages)
            if (matched.matches.isNullOrEmpty()) return matched.copy(how = nothingMatched(c, filter))
            val bounded = c.kind == ClientKind.MCP || c.kind == ClientKind.MCP_HTTP || c.kind == null
            return if (c.params["output"] == null && (c.form == AnswerForm.CONCISE || bounded)) LayoutOverview.fitMatches(matched, if (c.form == AnswerForm.CONCISE) io.yamsergey.dta.protocol.answers.AnswerFit.BUDGET else io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET, c.syntax) else matched
        }
        val taken = Instant.now()
        // The fallback's nodes carry no stable ids: nothing to open, so it is always whole.
        val keep = c.pkg != null && capture.source != CaptureSource.UIAUTOMATOR
        if (keep) captures.put(key, c.device, c.pkg!!, capture.copy(screenImage = null, screenWindows = null), taken.toEpochMilli())
        val info = CaptureInfo(taken.truncatedTo(ChronoUnit.MILLIS).toString())
        // A file target is the whole tree (FR-006), whatever the form.
        // D-237 (077 R4: the bound is a safety net): over MCP a detailed answer that does not fit the bound is the levels that fit, with what was left out and how to read it, like a concise one.
        val bounded = c.kind == ClientKind.MCP || c.kind == ClientKind.MCP_HTTP || c.kind == null
        val answer = if (keep && c.params["output"] == null && (c.form == AnswerForm.CONCISE || depth != null || bounded)) LayoutOverview.overview(capture, depth ?: if (c.form == AnswerForm.CONCISE) null else LayoutOverview.MAX_DEPTH, packages, c.syntax) else LayoutOverview.whole(capture, packages)
        return answer.copy(capture = info)
    }

    /** The tree as the call asks: in the answer, or with `output` whole in a file, one node a line (JSON Lines), the rest of the capture in the header. */
    private suspend fun layoutTree(c: Call): JsonElement {
        val capture = layout(c)
        if (c.params["output"] == null) return encode(LayoutCapture.serializer(), capture)
        // D-268: a filtered capture's matches are the file's items, not the header's and not the answer's.
        val head = (encode(LayoutCapture.serializer(), capture.copy(windows = emptyList(), matches = null, screenImage = null, screenWindows = null)) as JsonObject)
            .let { h -> if (capture.matches != null) JsonObject(h + ("matchCount" to JsonPrimitive(capture.matches!!.size))) else h }
        val header = buildJsonObject {
            put("op", "layout.tree"); put("device", c.device); c.pkg?.let { put("app", it) }; put("time", java.time.Instant.now().toString())
            head.forEach { (k, v) -> put(k, v) }
        }
        fun nodes(): Sequence<JsonElement> = capture.matches?.asSequence()?.map { DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.layout.Match.serializer(), it) }
            ?: capture.windows.asSequence().flatMapIndexed { w, window ->
            sequence {
                suspend fun SequenceScope<JsonElement>.visit(node: io.yamsergey.dta.protocol.layout.Node, parent: Long?) {
                    val flat = DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.layout.Node.serializer(), node.withChildren(emptyList())) as JsonObject
                    yield(JsonObject(mapOf("window" to JsonPrimitive(w), "parent" to (parent?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull), "node" to flat)))
                    node.children.forEach { visit(it, node.id) }
                }
                visit(window.root, null)
            }
        }
        val target = try {
            answerFiles.writeLines(c.string("output"), "layout.tree", header, nodes())
        } catch (e: IllegalArgumentException) { invalid(e.message ?: "the file cannot be written") }
        return JsonObject(head + ("file" to DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.answers.FileTarget.serializer(), target)))
    }

    /**
     * A network page (list, search, links): as one page, or with `output` every page of the query's cursor chain written to a file,
     * one row a line with its own hits, 1000 rows at a time (077 FR-006). The page's other statements are the file answer's header.
     */
    private suspend fun <P> pagedRows(c: Call, op: String, query: NetworkQuery, serializer: KSerializer<P>, fetch: suspend (NetworkQuery) -> P, next: (P) -> String?): JsonElement {
        val fields = c.strings("fields")
        val valid = if (op == "network.search") NETWORK_SEARCH_FIELDS else NETWORK_ENTRY_FIELDS
        io.yamsergey.dta.daemon.answers.RowFields.check(fields, valid, if (op == "network.search") "a search result" else "an entry")
        if (c.params["output"] == null) return io.yamsergey.dta.daemon.answers.RowFields.pick(withNothingMatched(c, encode(serializer, fetch(query))) as JsonObject, "entries", fields, valid, setOf("id"), "an entry")
        val pending = try { answerFiles.begin(c.string("output"), op, "jsonl") } catch (e: IllegalArgumentException) { invalid(e.message ?: "the file cannot be written") }
        try {
            var count = 0
            var q = query.copy(limit = 1000)
            var summary: JsonObject? = null
            fun line(e: JsonElement) { pending.out.write(DtaJson.encodeToString(JsonElement.serializer(), e).toByteArray(Charsets.UTF_8)); pending.out.write('\n'.code) }
            while (true) {
                val page = fetch(q)
                val json = encode(serializer, page) as JsonObject
                val rowMaps = listOf("archived", "hits", "matches", "fields")
                if (summary == null) {
                    summary = JsonObject(json.filterKeys { it != "entries" && it != "next" && it !in rowMaps })
                    // D-248 (072 FR-004): a file written for an agent says in its header that it is masked, whatever the page carried.
                    val head = if (c.kind == ClientKind.IDE || summary["redaction"] != null) summary
                        else (statedForAgents(summary, c.redact) as JsonObject)
                    line(JsonObject(buildJsonObject { put("op", op); put("device", c.device); put("app", c.app); put("time", java.time.Instant.now().toString()) } + head))
                }
                for (row in json["entries"] as? JsonArray ?: JsonArray(emptyList())) {
                    val id = ((row as? JsonObject)?.get("id") as? JsonPrimitive)?.content
                    val extra = rowMaps.mapNotNull { m -> ((json[m] as? JsonObject)?.get(id ?: "")?.let { m to it }) }.toMap()
                    val shownRow = if (fields == null) row else io.yamsergey.dta.daemon.answers.RowFields.item(row, fields, setOf("id"))
                    line(if (extra.isEmpty()) shownRow else JsonObject((shownRow as JsonObject) + extra))
                    count++
                }
                val more = next(page) ?: break
                q = q.copy(before = more)
            }
            val target = pending.commit(count)
            return JsonObject(summary!! + ("file" to DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.answers.FileTarget.serializer(), target)) + ("entries" to JsonPrimitive(count)))
        } catch (e: Throwable) {
            pending.abort()
            throw e
        }
    }

    /** The elements for [ids] of the client's own last capture of the app; an id it does not hold is refused naming it, with the selection kept. */
    private fun ownElements(c: Call, key: ClientKey, ids: List<Long>): List<io.yamsergey.dta.protocol.layout.SelectedElement> {
        val pkg = c.pkg ?: invalid("ids select nodes of your last capture of an app; name the app (the app parameter)")
        val taken = captures.get(key, c.device, pkg)
            ?: throw ClientException(ClientErrorCodes.NOT_FOUND, "you have no capture of $pkg to select from (you took none, or its app process ended or restarted since); call layout.tree for a new overview")
        val (found, missing) = io.yamsergey.dta.protocol.layout.Selections.byIds(taken.capture, ids)
        if (missing.isNotEmpty()) {
            val time = LocalTime.ofInstant(Instant.ofEpochMilli(taken.takenAt), ZoneId.systemDefault()).withNano(0)
            throw ClientException(ClientErrorCodes.NOT_FOUND, "node ${missing.joinToString { "#$it" }} is not in your last capture of $pkg (taken $time); the selection is unchanged. Call layout.tree for a new overview")
        }
        return found.map { (node, path) -> io.yamsergey.dta.protocol.layout.Selections.element(node, path, taken.takenAt, taken.capture.screen, taken.capture.source) }
    }

    private fun openNode(c: Call, key: ClientKey, node: Long, depth: Int?, packages: List<String>?): LayoutCapture {
        val pkg = c.pkg ?: invalid("node opens a part of your last capture of an app; name the app (the app parameter) or call layout.tree for a new overview")
        val taken = captures.get(key, c.device, pkg)
            ?: throw ClientException(ClientErrorCodes.NOT_FOUND, "node $node: you have no capture of $pkg to open it in (you took none, or its app process ended or restarted since); call layout.tree for a new overview")
        val opened = LayoutOverview.open(taken.capture, node, depth, packages, c.syntax)
            ?: throw ClientException(ClientErrorCodes.NOT_FOUND, "node $node is not in your last capture of $pkg (taken ${LocalTime.ofInstant(Instant.ofEpochMilli(taken.takenAt), ZoneId.systemDefault()).withNano(0)}); call layout.tree for a new overview")
        return opened.copy(capture = CaptureInfo(Instant.ofEpochMilli(taken.takenAt).toString()))
    }

    /** A filter that found nothing says what was searched (an empty list alone reads as a failure). */
    private fun nothingMatched(c: Call, filter: LayoutFilter): String {
        val searched = listOfNotNull(
            filter.text?.let { "text=\"$it\"" }, filter.type?.let { "type=$it" }, filter.resourceId?.let { "resourceId=$it" }, filter.rootId?.let { "under node $it" },
        ).joinToString(", ")
        return "no node matched $searched in the windows of ${c.pkg ?: "the screen"}; loosen the filter, or call ${c.syntax.op("layout.tree")} without one for an overview"
    }

    /** Feature 026: the list's selection as one HAR file; bodies through `network.body`'s path, redaction alike. */
    private suspend fun export(c: Call): io.yamsergey.dta.protocol.network.NetworkExportResult {
        val output = java.io.File(c.required("output"))
        // Feature 072 (FR-013): an agent's export follows the setting; the plugin's is redacted unless it chose Unredacted.
        val unredacted = c.bool("unredacted")
        if (unredacted && c.kind != ClientKind.IDE) invalid("an unredacted export is made from the plugin only (its export dialog); here the file follows the agents' setting")
        val redact = if (c.kind == ClientKind.IDE) !unredacted else c.redact
        val params = JsonObject(c.params.filterKeys { it != "output" && it != "format" && it != "unredacted" })
        return io.yamsergey.dta.daemon.network.NetworkExport(
            page = { q -> ops.network(c.device, c.app, q) },
            entry = { id -> ops.networkEntry(c.device, c.app, id, redact) },
            body = { id, part, file ->
                val result = ops.networkBody(c.device, c.app, id, part, BodyOutput.File(file.path), redact)
                // D-111: a body a redacted export withholds is left out saying so, not "no bytes stored".
                if (!file.exists()) result.redaction?.withheld?.takeIf { it.isNotEmpty() }?.let { error("cannot be redacted (${it.joinToString("; ")}); an unredacted export is made from the plugin's export dialog") }
                check(file.exists()) { "no bytes stored" }
                result.redaction
            },
            version = version,
            redacted = redact,
            scratch = scratch,
            catchUp = { q -> ops.networkCatchUp(c.device, c.app, q) },
        ).export(query(params, redact), output)
    }

    private suspend fun body(c: Call): BodyResult {
        val id = c.required("id")
        val part = c.string("part")?.let { wire -> BodyPart.entries.first { DtaJson.encodeToString(BodyPart.serializer(), it).trim('"') == wire } }
            ?: if (ops.networkEntry(c.device, c.app, id, false).entry is WsMessageEntry) BodyPart.MESSAGE else BodyPart.RESPONSE
        val output = c.string("output")?.let { BodyOutput.File(it, decoded = !c.bool("raw"), structured = c.bool("structured")) } ?: BodyOutput.Text
        return ops.networkBody(c.device, c.app, id, part, output, c.redact)
    }

    /** A folder the daemon reads, or sources (and derived mappings) a client read (feature 013, research R1). */
    private fun schemaSync(c: Call): SyncResult {
        val folder = c.string("folder")
        val inline = (c.params["sources"] as? JsonObject)?.mapValues { (it.value as JsonPrimitive).content }
        if ((folder == null) == (inline == null)) invalid("give the project folder, or sources a client read itself")
        val derived = c.string("mappings")?.let { text ->
            try {
                DtaJson.decodeFromString(ListSerializer(DerivedMappingWire.serializer()), text).map { it.toDerived() }
            } catch (e: Exception) {
                invalid("mappings is not a JSON list of derived mappings: ${e.message}")
            }
        }.orEmpty()
        if (folder != null) {
            val dir = File(folder)
            if (!dir.isDirectory) notFound("folder", folder)
            val found = ProtoDiscovery.discover(dir)
            return ops.networkSchemaSync(c.app, SchemaOrigin(OriginKind.FOLDER, dir.canonicalPath, "cli"), found.files, derived, found.notes)
        }
        return ops.networkSchemaSync(c.app, SchemaOrigin(OriginKind.PROJECT, c.string("origin"), "ide"), inline!!, derived, emptyList())
    }

    /** The name the list shows: the one given, else the script file's name, else "script". */
    private fun scriptName(c: Call): String = c.string("name")?.takeIf { it.isNotBlank() } ?: c.string("path")?.let { File(it).name }?.takeIf { it.isNotBlank() } ?: "script"

    private fun scriptOrigin(c: Call): ScriptOrigin? = when (val o = c.string("origin")) {
        null -> null
        "user" -> ScriptOrigin.USER
        "rule" -> ScriptOrigin.RULE
        else -> invalid("origin: takes user or rule; was '$o'")
    }

    private fun runnableSource(c: Call): String = scriptSource(c).also {
        if (io.yamsergey.dta.protocol.network.ScriptRedaction.carriesMask(it)) {
            invalid("this source has a masked value in it ([redacted …]), as an agent reads a script: the app would run with the mask for the value. Set it with the real value")
        }
    }

    private fun scriptSource(c: Call): String {
        c.string("source")?.let { return it }
        val path = c.string("path") ?: invalid("give the script as 'source' (text) or 'path' (a file)")
        val file = File(path)
        if (!file.isFile) notFound("script file", path)
        return file.readText()
    }

    private fun schemaInput(c: Call): SchemaInput {
        val inline = (c.params["sources"] as? JsonObject)?.mapValues { (it.value as JsonPrimitive).content }.orEmpty()
        val paths = c.strings("paths").orEmpty().map(::File)
        paths.firstOrNull { !it.exists() }?.let { notFound("schema path", it.path) }
        if (paths.size == 1 && paths[0].isFile && !paths[0].name.endsWith(".proto")) {
            return SchemaInput.DescriptorSet(paths[0].readBytes())
        }
        val files = buildMap {
            putAll(inline)
            paths.forEach { path ->
                if (path.isDirectory) {
                    path.walkTopDown().filter { it.isFile && it.name.endsWith(".proto") }
                        .forEach { put(it.relativeTo(path).invariantSeparatorsPath, it.readText()) }
                } else {
                    put(path.name, path.readText())
                }
            }
        }
        if (files.isEmpty()) invalid("give .proto files or directories, or one descriptor-set file, in 'paths' (or sources inline)")
        return SchemaInput.ProtoSources(files)
    }

    private fun mapping(c: Call) = BodyMappingSpec(
        urlPattern = c.required("urlPattern"),
        part = MappingPart.entries.first { it.name.lowercase() == c.required("part") },
        schema = c.required("schema"),
        type = c.required("type"),
        method = c.string("method"),
        direction = c.string("direction")?.let { d -> Direction.entries.first { it.name.lowercase() == d } },
    )

    private fun formatRule(c: Call) = io.yamsergey.dta.protocol.network.FormatRuleSpec(
        name = c.string("name")?.takeIf { it.isNotBlank() } ?: "custom",
        urlPattern = c.required("urlPattern"),
        direction = c.string("direction")?.let { d -> Direction.entries.firstOrNull { it.name.lowercase() == d } ?: invalid("direction must be out or in") },
        pattern = c.string("pattern")?.takeIf { it.isNotEmpty() },
        kind = c.string("kind")?.takeIf { it.isNotEmpty() },
        idPath = c.string("idPath")?.takeIf { it.isNotEmpty() },
        topic = c.string("topic")?.takeIf { it.isNotEmpty() },
        payload = c.string("payload")?.takeIf { it.isNotEmpty() },
        payloadFormat = c.string("payloadFormat")?.let { f -> io.yamsergey.dta.protocol.network.PayloadFormat.entries.firstOrNull { it.name.lowercase() == f } ?: invalid("payloadFormat must be json or text") }
            ?: io.yamsergey.dta.protocol.network.PayloadFormat.JSON,
    )

    // --- Errors

    /** [e] as a call answers it, for a stream that says its failure in an event instead. */
    fun refusal(e: Exception, pkg: String?): ClientException? = translate(e, pkg) as? ClientException

    private fun translate(e: Exception, pkg: String?): Exception = when (e) {
        is ClientException -> e
        is io.yamsergey.dta.daemon.runtime.HeapRefusal -> ClientException(ClientErrorCodes.NOT_AVAILABLE, e.message ?: "heap refused", unavailable("heap", e.message ?: "refused"))
        is InvalidParamsException -> ClientException(ErrorCodes.INVALID_PARAMS, e.message ?: "invalid params")
        is SchemaException -> ClientException(ErrorCodes.INVALID_PARAMS, e.message ?: "invalid schema")
        is SerializationException -> ClientException(ErrorCodes.INVALID_PARAMS, e.message?.lineSequence()?.first() ?: "invalid params")
        is SidekickRpcException -> when {
            e.message?.startsWith("unknown entry id") == true -> ClientException(ClientErrorCodes.NOT_FOUND, e.message!!)
            e.code == ErrorCodes.INVALID_PARAMS -> ClientException(ErrorCodes.INVALID_PARAMS, e.message ?: "invalid params")
            else -> ClientException(e.code, e.message ?: "app error", e.details)
        }
        is BodyNotDecodedException -> ClientException(
            ClientErrorCodes.NOT_AVAILABLE,
            "${e.message}; fetch the raw bytes with output (and raw) instead",
            unavailable("decoding", e.decoding.reason ?: "not decoded"),
        )
        is BinaryBodyException -> ClientException(ClientErrorCodes.NOT_AVAILABLE, e.message ?: "binary body", unavailable("text", "binary body"))
        // 079: a paused app is not an app without DTA: the sentence says so, and that the copy still answers.
        is io.yamsergey.dta.daemon.adb.AppPausedException -> ClientException(ClientErrorCodes.NOT_AVAILABLE, e.message!!, unavailable("connection", "paused"))
        is io.yamsergey.dta.daemon.adb.AppNotRunningException -> ClientException(
            ClientErrorCodes.NOT_AVAILABLE,
            // D-446: with its history known to this computer the app has DTA; that is not the cause to offer.
            if (e is io.yamsergey.dta.daemon.adb.HistoryUnreadException) e.message!! else "${e.message}; DTA works only in apps built with DTA inside.",
            // 081 (D-426): the plugin tells a history it could not read from any other refusal.
            if (e is io.yamsergey.dta.daemon.adb.HistoryUnreadException) JsonObject(unavailable("connection", e.message ?: "app not running") + (io.yamsergey.dta.protocol.ops.ClientErrorCodes.HISTORY_NOT_READ to JsonPrimitive(true)))
            else unavailable("connection", e.message ?: "app not running"),
        )
        // The app has DTA, of another version: say that and the remedy, not "is it built with DTA?" (spec 001 FR-003).
        is io.yamsergey.dta.daemon.connection.VersionIncompatibleException -> ClientException(
            ClientErrorCodes.NOT_AVAILABLE,
            e.message ?: "incompatible sidekick version",
            unavailable("connection", e.message ?: "incompatible sidekick version"),
        )
        is ConnectException -> ClientException(
            ClientErrorCodes.NOT_AVAILABLE,
            unreachable(pkg, e),
            stalledToo(e, unavailable("connection", e.message ?: "unreachable")),
        )
        is ConnectionLostException, is RequestTimeoutException ->
            ClientException(ClientErrorCodes.NOT_AVAILABLE, e.message ?: "app connection lost", stalledToo(e, unavailable("connection", e.message ?: "lost")))
        // 070: not a failure: a newer query of the same view replaced this one.
        is io.yamsergey.dta.daemon.network.HostIndex.SupersededException -> ClientException(ClientErrorCodes.SUPERSEDED, e.message ?: "superseded")
        is AdbUnavailableException -> ClientException(ClientErrorCodes.NOT_AVAILABLE, e.message ?: "adb not available", unavailable("adb", e.message ?: "not found"))
        else -> ClientException(ErrorCodes.INTERNAL, "${e.javaClass.simpleName}: ${e.message?.lineSequence()?.firstOrNull() ?: "internal error"}")
    }

    private fun unavailable(capability: String, reason: String) = buildJsonObject { put("capability", capability); put("reason", reason) }

    /** 081: an app that is there and did not answer is told apart, so the plugin says so where its list would read as empty. */
    private fun stalledToo(e: Throwable, details: JsonObject) =
        if (e.isStall()) JsonObject(details + (io.yamsergey.dta.protocol.ops.ClientErrorCodes.APP_STALLED to JsonPrimitive(true))) else details

    private inline fun <T> knownFlow(ref: String?, read: () -> T): T = try {
        read()
    } catch (_: io.yamsergey.dta.daemon.timeline.FlowStore.UnknownFlow) {
        notFound("flow", ref.orEmpty())
    }

    private fun notFound(what: String, id: String): Nothing =
        throw ClientException(ClientErrorCodes.NOT_FOUND, "No $what '$id'", buildJsonObject { put("what", what); put("id", id) })

    private fun invalid(message: String): Nothing = throw InvalidParamsException(message)

    /** Feature 074: snapshots live in the daemon, per app run. */
    private val heap = io.yamsergey.dta.daemon.runtime.HeapService()

    private suspend fun <T> heapArgs(block: suspend () -> T): T =
        try { block() } catch (e: IllegalArgumentException) { invalid(e.message ?: "invalid argument") }

    private fun heapSidekick(c: Call) = object : io.yamsergey.dta.daemon.runtime.HeapSidekick {
        private val data = ops.data(c.device, c.app)
        override suspend fun run() = data.runtime("runtime_heap_run", io.yamsergey.dta.protocol.data.HeapRunInfo.serializer(), JsonObject(emptyMap()))
        override suspend fun instances(className: String, offset: Int, limit: Int, subclasses: Boolean) = data.runtime(
            "runtime_heap_instances", io.yamsergey.dta.protocol.data.HeapInstancesPage.serializer(),
            buildJsonObject { put("class", className); put("offset", offset); put("limit", limit); put("subclasses", subclasses) },
        )
        override suspend fun fields(instance: Long, values: Boolean, offset: Int, limit: Int?, internals: Boolean) = data.runtime(
            "runtime_heap_fields", io.yamsergey.dta.protocol.data.HeapFieldsRead.serializer(),
            buildJsonObject { put("instance", instance); put("values", values); if (offset > 0) put("offset", offset); limit?.let { put("limit", it) }; if (internals) put("internals", true) },
        )
        override suspend fun walk(maxPauseMs: Long, gc: Boolean, timeout: kotlin.time.Duration) = data.runtime(
            "runtime_heap_walk", io.yamsergey.dta.protocol.data.HeapWalk.serializer(),
            buildJsonObject { put("maxPauseMs", maxPauseMs); put("gc", gc) },
            timeout,
        )
    }

    companion object {
        internal fun unreachable(pkg: String?, e: io.yamsergey.dta.daemon.connection.ConnectException): String =
            "Cannot reach DTA inside ${pkg ?: "the app"}: ${e.message}" +
                if (e is io.yamsergey.dta.daemon.connection.DiagnosedConnectException) "" else ". Is the app running and built with DTA?"

        private fun spec(vararg keys: String, narrowing: String? = null, param: String? = null, field: String? = null, cursor: ((JsonObject, String, List<JsonElement>) -> String?)? = null) =
            io.yamsergey.dta.protocol.answers.AnswerFit.Spec(keys.toList(), narrowing, cursorParam = param, cursor = cursor, cursorField = field)

        /** The most rows of one `data.db.query` page (G1); a file takes the whole result [DB_FILE_PAGE] rows at a time. */
        const val DB_MAX_PAGE = 1000
        private const val DB_FILE_PAGE = 500

        /** The first bytes of a long text file an agent's concise read shows (G1); more of it goes to a file. */
        private const val FILE_HEAD = 24 * 1024

        /** 077 FR-003: the fields an item of each list can be narrowed to (its ids, `id` or `seq`, always stay). */
        private val NETWORK_ENTRY_FIELDS = io.yamsergey.dta.daemon.answers.RowFields.names(
            io.yamsergey.dta.protocol.network.HttpEntry.serializer().descriptor, io.yamsergey.dta.protocol.network.WsConnectionEntry.serializer().descriptor,
            io.yamsergey.dta.protocol.network.WsMessageEntry.serializer().descriptor, io.yamsergey.dta.protocol.network.LinkEntry.serializer().descriptor,
        ) + "type"
        private val NETWORK_SEARCH_FIELDS = io.yamsergey.dta.daemon.answers.RowFields.names(io.yamsergey.dta.protocol.network.EntryHits.serializer().descriptor)
        private val DI_FIELDS = io.yamsergey.dta.daemon.answers.RowFields.names(io.yamsergey.dta.protocol.data.DiBinding.serializer().descriptor) + "graph"
        private val SCRIPT_LOG_FIELDS = io.yamsergey.dta.daemon.answers.RowFields.names(io.yamsergey.dta.protocol.network.ScriptLogLine.serializer().descriptor)

        private const val HEAP_COMPARE = "runtime.heap.compare"

        /** The ViewModel listing: the first ViewModel stays whatever its size (D-290), the rest is stated. */
        private val VIEWMODELS_FIT = io.yamsergey.dta.protocol.answers.AnswerFit.Spec(
            listOf("viewModels"), "filter by a class name", ownFile = true, keepFirst = true, opening = io.yamsergey.dta.protocol.answers.AnswerFit.Opening("runtime.viewmodel", "part", "<id>"),
        )

        /** Answers whose list sits inside an object: (the object, the list in it, the name it is cut under). */
        private val NESTED = mapOf(
            HEAP_COMPARE to listOf(Triple("comparison", "rows", "rows")),
            "runtime.heap.fields" to listOf(Triple("fields", "fields", "fieldList")),
            // D-268: an entry's head is whole; its headers are the lists that are cut (the bodies are read with network.body).
            "network.entry" to listOf(Triple("entry", "requestHeaders", "requestHeaders"), Triple("entry", "responseHeaders", "responseHeaders")),
        )

        private val DI = io.yamsergey.dta.protocol.answers.AnswerFit.Spec(
            listOf("bindings"), "filter by a graph name or a type", opening = io.yamsergey.dta.protocol.answers.AnswerFit.Opening("runtime.di", "binding", "<id>"),
        )

        private val ROWS = io.yamsergey.dta.protocol.answers.AnswerFit.Spec(
            listOf("rows"), "a smaller limit, fewer columns, a where clause", cursorParam = "offset",
            cursor = { a, _, kept -> (((a["offset"] as? JsonPrimitive)?.longOrNull ?: 0L) + kept.size).toString() },
        )

        /** A network page's rows: cut with their per-row maps, and read on with `before` = the last row kept (D-049, 071 FR-003). */
        private fun pageSpec() = io.yamsergey.dta.protocol.answers.AnswerFit.networkPage()

        /** 077 G1: the operations whose answer is a list (or lists) cut to the budget for an agent, and written whole to `output`. */
        private val FITS: Map<String, io.yamsergey.dta.protocol.answers.AnswerFit.Spec> = mapOf(
            "data.list" to spec("stores"),
            "data.db.schema" to spec("objects"),
            "data.prefs.read" to spec("entries"),
            "data.proto.read" to spec("decoded", narrowing = "type decodes with a schema of the app, by name"),
            "data.files.list" to spec("entries", narrowing = "path names a smaller folder", param = "offset") { a, _, kept ->
                ((a["offset"] as? JsonPrimitive)?.longOrNull ?: 0L).plus(kept.size).toString()
            },
            "runtime.viewmodels" to VIEWMODELS_FIT,
            "runtime.heap.fields" to io.yamsergey.dta.protocol.answers.AnswerFit.Spec(
                listOf("fieldList"), "open one field's object with its id (runtime.heap.fields instance=<ref>)", cursorParam = "offset",
                cursor = { a, _, kept -> (((a["fields"] as? JsonObject)?.get("offset") as? JsonPrimitive)?.longOrNull ?: 0L).plus(kept.size).toString() },
                // D-262, 078: the elements of an array or a collection past the page's cap (1000), stated with the ones cut for the budget.
                beyond = { a ->
                    val f = a["fields"] as? JsonObject
                    val elements = (f?.get("elements") as? JsonPrimitive)?.longOrNull
                    if (elements == null) emptyMap() else mapOf("fieldList" to (elements - ((f["offset"] as? JsonPrimitive)?.longOrNull ?: 0L) - ((a["fieldList"] as? JsonArray)?.size ?: 0)).toInt())
                },
            ),
            "network.entry" to spec("requestHeaders", "responseHeaders", "messages", narrowing = "a body is read on its own with network body; the rest of the entry is in the answer"),
            "runtime.viewmodel" to io.yamsergey.dta.protocol.answers.AnswerFit.Spec(
                listOf("children", "value"), "a smaller limit or depth, or open a child by its part", cursorParam = "offset", parallel = true,
                cursor = { a, _, kept -> (((a["offset"] as? JsonPrimitive)?.longOrNull ?: 0L) + kept.size).toString() },
                // D-290: what comes after the page asked for (its limit) is read on from the same cursor as what the budget cut.
                beyond = { a ->
                    val shown = (a["children"] as? JsonArray)?.size ?: 0
                    val total = (a["total"] as? JsonPrimitive)?.longOrNull
                    if (shown == 0 || total == null) emptyMap() else mapOf("children" to (total - ((a["offset"] as? JsonPrimitive)?.longOrNull ?: 0L) - shown).toInt())
                },
            ),
            HEAP_COMPARE to spec("rows", narrowing = "top, package or origin, or a comparison against a nearer snapshot"),
            "runtime.threads" to spec("threads", narrowing = "filter by a name, or leave the stacks out"),
            "runtime.functions" to spec("functions"),
            "runtime.activities" to spec("activities"),
            "runtime.navigation" to spec("hosts"),
            "state.graph" to spec("nodes", "transitions", narrowing = "facets, fewer facets give coarser states, or minHoldMs"),
            "state.path" to spec("steps", narrowing = "facets"),
            "timeline.causes" to spec("nodes", "links", narrowing = "a smaller depth"),
            "runtime.heap.instances" to io.yamsergey.dta.protocol.answers.AnswerFit.Spec(
                listOf("instances"), "a smaller limit, or the exact class", cursorParam = "offset", ownFile = true,
                cursor = { a, _, kept -> (((a["offset"] as? JsonPrimitive)?.longOrNull ?: 0L) + kept.size).toString() },
                // D-261, D-264: the instances of the class after this page (the page's own limit) are their own entry (`more`); the page's cut for the budget is `items`.
                beyondKind = io.yamsergey.dta.protocol.answers.OmittedItem.MORE,
                beyond = { a -> mapOf("instances" to (((a["total"] as? JsonPrimitive)?.longOrNull ?: 0L) - ((a["offset"] as? JsonPrimitive)?.longOrNull ?: 0L) - ((a["instances"] as? JsonArray)?.size ?: 0)).toInt()) },
            ),
            "network.list" to pageSpec(), "network.search" to pageSpec(), "links.list" to pageSpec(),
            "network.script.logs" to spec("lines", param = "since", field = "next") { _, _, kept -> ((kept.lastOrNull() as? JsonObject)?.get("seq") as? JsonPrimitive)?.longOrNull?.plus(1)?.toString() },
        )

        /** The operations whose answers carry secrets: to an agent kind they carry a redaction statement (feature 072). */
        private val REDACTING = setOf(
            "network.list", "network.search", "network.entry", "network.body", "network.export", "links.list", "links.entry",
            "network.script.set", "network.script.list", "network.script.status", "network.script.enable", "network.script.logs",
            "runtime.heap.fields", "timeline.events", "timeline.causes", "timeline.sequence", "state.current", "state.graph", "state.path",
            // 077 FR-027: the app's own values.
            "runtime.viewmodels", "runtime.viewmodel", "runtime.navigation", "runtime.activities",
            "data.prefs.read", "data.db.query", "data.files.read", "data.proto.read",
        )

        /** What a client other than the plugin is told when it tries to change the agents' setting. */
        const val STORAGE_SETTING_TEXT = "Only the DTA plugin can change where history is kept (Settings › Tools › DTA › Network history)."
        const val AGENTS_SETTING_TEXT = "changed from the plugin's settings (Agents/MCP)"
    }

    /** 077 D1: the listing in the call's form (concise for agents), `fields` chosen, or the whole listing in a file (`output`). */
    private suspend fun viewModels(c: Call): JsonElement {
        val file = c.params["output"] != null
        val forward = JsonObject(c.forward().filterKeys { it != "output" && it != "fields" } + ("form" to JsonPrimitive(if (file) io.yamsergey.dta.protocol.answers.AnswerForm.DETAILED else c.form)))
        val unordered = ops.data(c.device, c.app).runtime("runtime_viewmodels", io.yamsergey.dta.protocol.data.ViewModelList.serializer(), forward)
        // D-238 (FR-010): the app's stores come in no fixed order (hash order); one order, so that two reads and two clients agree and a cut keeps the same leading items.
        // D-270: how to read on a cut list in the syntax of the connection that asked.
        fun told(p: io.yamsergey.dta.protocol.data.PropertyInfo) = if (p.omitted.isNullOrEmpty()) p else p.copy(how = io.yamsergey.dta.protocol.data.ViewModelHow.text(c.kind, p.omitted!!))
        val raw = unordered.copy(viewModels = unordered.viewModels.sortedWith(compareBy({ it.owner.orEmpty() }, { it.className }, { it.key.orEmpty() }, { it.id }))
            .map { vm -> vm.copy(properties = vm.properties.map(::told), savedState = vm.savedState?.map(::told)) })
        val (answered, info) = if (c.redact) io.yamsergey.dta.protocol.data.ValueRedaction.viewModels(raw) else raw to null
        val list = if (c.drawsValues) answered else io.yamsergey.dta.protocol.data.ValueRedaction.unmarked(answered)
        val redaction = info?.let { DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.RedactionInfo.serializer(), it) }
        if (file) {
            val header = buildJsonObject { put("op", "runtime.viewmodels"); put("device", c.device); put("app", c.app); put("time", java.time.Instant.now().toString()) }
            return try {
                io.yamsergey.dta.daemon.runtime.RuntimeAnswers.viewModelsFile(runtimeFiles, c.string("output"), header, list, redaction?.let { buildJsonObject { put("redaction", it) } } ?: JsonObject(emptyMap()))
            } catch (e: IllegalArgumentException) { invalid(e.message ?: "the file cannot be written") }
        }
        return io.yamsergey.dta.daemon.runtime.RuntimeAnswers.viewModels(list, c.strings("fields"), c.string("filter"), redaction, c.syntax)
    }

    /** D-232: a result row as `{column: cell}`; a repeated column name is told apart by `#2`, `#3`. */
    private fun rowObject(columns: List<String>, row: List<io.yamsergey.dta.protocol.data.Cell>): JsonObject {
        val seen = HashMap<String, Int>()
        return JsonObject(columns.indices.associate { i ->
            val n = seen.merge(columns[i], 1, Int::plus)!!
            (if (n == 1) columns[i] else "${columns[i]}#$n") to DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.data.Cell.serializer(), row[i])
        })
    }

    /** 077 E1: the live instances (subclasses when asked), `fields` chosen, or the page written whole to a file (`output`). */
    private suspend fun heapInstances(c: Call): JsonElement {
        val answer = heapArgs { heap.instances(c.app, heapSidekick(c), c.required("class"), c.long("offset")?.toInt(), c.long("limit")?.toInt(), c.bool("subclasses")) }
        if (c.params["output"] != null) {
            val header = buildJsonObject { put("op", "runtime.heap.instances"); put("device", c.device); put("app", c.app); put("time", java.time.Instant.now().toString()); put("class", answer.className); put("total", answer.total) }
            return try {
                io.yamsergey.dta.daemon.runtime.RuntimeAnswers.heapInstancesFile(runtimeFiles, c.string("output"), header, answer)
            } catch (e: IllegalArgumentException) { invalid(e.message ?: "the file cannot be written") }
        }
        return io.yamsergey.dta.daemon.runtime.RuntimeAnswers.heapInstances(answer, c.strings("fields"), c.syntax)
    }

    private val runtimeFiles = io.yamsergey.dta.daemon.files.AnswerFile()

    private fun withRedaction(answer: JsonElement, info: io.yamsergey.dta.protocol.network.RedactionInfo): JsonElement =
        JsonObject((answer as JsonObject) + ("redaction" to DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.RedactionInfo.serializer(), info)))

    /** A script as this connection reads it: an agent's answer masks the secrets written in it (072). */
    private fun scriptAnswer(c: Call, script: ScriptInfo): JsonElement {
        if (!c.redact) return encode(ScriptInfo.serializer(), script)
        val masked = ArrayList<io.yamsergey.dta.protocol.network.MaskedLocation>()
        val shown = io.yamsergey.dta.protocol.network.ScriptRedaction.script(script, masked)
        return withRedaction(encode(ScriptInfo.serializer(), shown), io.yamsergey.dta.protocol.network.RedactionInfo(masked = masked))
    }

    private fun scriptList(c: Call, list: ScriptList): JsonElement {
        if (!c.redact) return encode(ScriptList.serializer(), list)
        val masked = ArrayList<io.yamsergey.dta.protocol.network.MaskedLocation>()
        val shown = list.copy(scripts = list.scripts.map { io.yamsergey.dta.protocol.network.ScriptRedaction.script(it, masked) })
        return withRedaction(encode(ScriptList.serializer(), shown), io.yamsergey.dta.protocol.network.RedactionInfo(masked = masked))
    }

    private fun scriptLogs(c: Call, page: ScriptLogPage): JsonObject {
        if (!c.redact) return encode(ScriptLogPage.serializer(), page) as JsonObject
        val masked = ArrayList<io.yamsergey.dta.protocol.network.MaskedLocation>()
        val shown = page.copy(lines = page.lines.map { io.yamsergey.dta.protocol.network.ScriptRedaction.line(it, masked) })
        return withRedaction(encode(ScriptLogPage.serializer(), shown), io.yamsergey.dta.protocol.network.RedactionInfo(masked = masked)) as JsonObject
    }

    /** 077 F1: a runtime read whose values are masked for agents (the plugin's connection reads them as they are). */
    private suspend fun <T> rtMasked(c: Call, method: String, s: KSerializer<T>, mask: (T) -> Pair<T, io.yamsergey.dta.protocol.network.RedactionInfo>, params: JsonObject = c.forward()): JsonElement {
        val value = ops.data(c.device, c.app).runtime(method, s, params)
        @Suppress("UNCHECKED_CAST")
        fun answer(v: T): T = if (v is io.yamsergey.dta.protocol.data.ViewModelPart && !c.drawsValues) io.yamsergey.dta.protocol.data.ValueRedaction.unmarked(v) as T else v
        if (!c.redact) return encode(s, answer(value))
        val (masked, info) = mask(value)
        return withRedaction(encode(s, answer(masked)), info)
    }

    /**
     * 077 F1, G1: rows masked for agents. A page is at most [DB_MAX_PAGE] rows; an agent's concise page also fits the budget (the rows that fit,
     * `omitted`, and the `offset` to read on at). `output` writes the whole result, page after page, as JSON Lines: a header, then a row a line, an object of column to cell (a repeated column name gets `#2`, `#3`).
     */
    private suspend fun dbQuery(c: Call): JsonElement {
        val data = ops.data(c.device, c.app)
        c.long("limit")?.let { if (it !in 1..DB_MAX_PAGE) invalid("limit is the rows of one page, 1 to $DB_MAX_PAGE (was $it): read on with offset, or give output=<file> for the whole result") }
        val fields = c.strings("fields")
        /** 077 FR-003: `fields` of a query are columns of its result; a row has no id, so only the chosen columns stay. */
        fun narrow(p: io.yamsergey.dta.protocol.data.QueryPage): io.yamsergey.dta.protocol.data.QueryPage {
            if (fields == null) return p
            io.yamsergey.dta.daemon.answers.RowFields.check(fields, p.columns, "a column of the result")
            val keep = p.columns.indices.filter { p.columns[it] in fields }
            return p.copy(columns = keep.map { p.columns[it] }, rows = p.rows.map { r -> keep.map { r[it] } })
        }
        if (c.params["output"] == null) {
            val page = data.query(c.forward())
            val (redacted, info) = if (c.redact) io.yamsergey.dta.protocol.data.ValueRedaction.query(page) else page to null
            val shown = narrow(redacted)
            val answer = encode(io.yamsergey.dta.protocol.data.QueryPage.serializer(), shown)
            val withInfo = (info?.let { withRedaction(answer, it) } ?: answer) as JsonObject
            if (c.form != AnswerForm.CONCISE && !c.bounded) return withInfo
            val fitted = io.yamsergey.dta.protocol.answers.AnswerFit.fit("data.db.query", withInfo, ROWS, if (c.form == AnswerForm.CONCISE) io.yamsergey.dta.protocol.answers.AnswerFit.BUDGET else io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET, c.syntax)
            // A page that fits still says that the result goes on, and where.
            val left = (shown.total ?: 0) - shown.offset - shown.rows.size
            if (fitted !== withInfo || left <= 0) return fitted
            return io.yamsergey.dta.protocol.answers.AnswerFit.statement(
                "data.db.query", fitted, listOf(io.yamsergey.dta.protocol.answers.AnswerFit.Left("rows", left, shown.total!! - shown.offset, (shown.offset + shown.rows.size).toString())), ROWS, c.syntax,
            )
        }
        val start = c.long("offset")?.toInt() ?: 0
        fun pageAt(offset: Int) = JsonObject(c.forward() + ("offset" to JsonPrimitive(offset)) + ("limit" to JsonPrimitive(DB_FILE_PAGE)))
        var page = data.query(pageAt(start))
        val (firstRedacted, info) = if (c.redact) io.yamsergey.dta.protocol.data.ValueRedaction.query(page) else page to null
        val first = narrow(firstRedacted)
        val header = buildJsonObject {
            put("op", "data.db.query"); put("device", c.device); put("app", c.app); put("time", java.time.Instant.now().toString())
            put("store", first.store); put("columns", JsonArray(first.columns.map { JsonPrimitive(it) })); first.total?.let { put("total", it) }
            info?.let { put("redaction", DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.RedactionInfo.serializer(), it)) }
        }
        val pending = try { runtimeFiles.begin(c.string("output"), "data.db.query", "jsonl") } catch (e: IllegalArgumentException) { invalid(e.message ?: "the file cannot be written") }
        try {
            fun line(e: JsonElement) { pending.out.write(DtaJson.encodeToString(JsonElement.serializer(), e).toByteArray(Charsets.UTF_8)); pending.out.write('\n'.code) }
            line(header)
            var count = 0
            var shown = first
            while (true) {
                for (row in shown.rows) { line(rowObject(shown.columns, row)); count++ }
                val at = start + count
                if (page.rows.size < DB_FILE_PAGE || (page.total != null && at >= page.total!!) || page.rows.isEmpty()) break
                page = data.query(pageAt(at))
                shown = narrow(if (c.redact) io.yamsergey.dta.protocol.data.ValueRedaction.query(page).first else page)
            }
            val target = pending.commit(count)
            return buildJsonObject {
                put("file", DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.answers.FileTarget.serializer(), target))
                put("store", first.store); put("columns", JsonArray(first.columns.map { JsonPrimitive(it) }))
                first.total?.let { put("total", it) }
                info?.let { put("redaction", DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.RedactionInfo.serializer(), it)) }
            }
        } catch (e: Throwable) {
            pending.abort()
            throw e
        }
    }

    /** 077 F1: for agents with masking on, a text file is one masked value, a binary file is not given, in the answer or in `output`. */
    private suspend fun filesRead(c: Call): JsonElement {
        val data = ops.data(c.device, c.app)
        val path = c.required("path")
        if (!c.redact) {
            if (c.string("output") == null && (c.form == AnswerForm.CONCISE || c.bounded)) {
                // 077 G1: a long text file is its first part, with what is left out and how to get the rest; the file as a whole goes to `output`.
                var keep = FILE_HEAD
                while (true) {
                    val head = data.filesHead(path, keep) ?: break
                    val answer = encode(io.yamsergey.dta.protocol.data.FileContent.serializer(), head) as JsonObject
                    val said = JsonObject(
                        answer + ("omitted" to JsonArray(listOf(DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.answers.OmittedItem.serializer(), io.yamsergey.dta.protocol.answers.OmittedItem.items((head.sizeBytes - (head.text?.toByteArray()?.size ?: 0)).toInt(), null, "bytes"))))) +
                            ("how" to JsonPrimitive("data.files.read shows the first ${head.text?.toByteArray()?.size} of ${head.sizeBytes} bytes of $path: give ${c.syntax.file} to save the whole file on this machine")),
                    )
                    if (DtaJson.encodeToString(JsonObject.serializer(), said).toByteArray().size <= (if (c.form == AnswerForm.CONCISE) io.yamsergey.dta.protocol.answers.AnswerFit.BUDGET else io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET) - io.yamsergey.dta.protocol.answers.AnswerFit.ENVELOPE || keep < 1024) return said
                    keep /= 2
                }
            }
            return encode(io.yamsergey.dta.protocol.data.FileContent.serializer(), data.filesRead(path, c.string("output"), if (c.kind == ClientKind.IDE) io.yamsergey.dta.daemon.data.DataService.IDE_INLINE else io.yamsergey.dta.daemon.data.DataService.INLINE.toLong()))
        }
        val content = try {
            data.filesRead(path, null)
        } catch (e: InvalidParamsException) {
            invalid("masked: $path is too large to mask (text files up to 1 MiB are given to agents while values are masked); the plugin reads it")
        }
        if (content.text == null) invalid("masked: binary file $path is not given to agents while values are masked (a binary file cannot be masked); the plugin reads it, or turn redaction for agents off in the plugin's settings")
        val (masked, info) = io.yamsergey.dta.protocol.data.ValueRedaction.fileText(content)
        val shown = if (c.string("output") == null) masked else {
            val target = try {
                runtimeFiles.write(c.string("output"), "data.files.read", "txt", masked.text!!.toByteArray(Charsets.UTF_8))
            } catch (e: IllegalArgumentException) { invalid(e.message ?: "the file cannot be written") }
            io.yamsergey.dta.protocol.data.FileContent(path, target.sizeBytes, output = target.path, sha256 = target.sha256, file = target.copy(items = 1))
        }
        return withRedaction(encode(io.yamsergey.dta.protocol.data.FileContent.serializer(), shown), info)
    }

    /**
     * 077 G1 (FR-004): the dependency-injection graphs as an overview for an agent: every graph with its binding count and one line a binding
     * (id, type, kind, created), as many as fit the budget; `binding` opens one binding by its id with what it depends on and what uses it;
     * `output` writes every binding, one a line. Detailed (the plugin, the command line) is the whole report.
     */
    private suspend fun di(c: Call): JsonElement {
        val fetched = ops.data(c.device, c.app).runtime("runtime_di", io.yamsergey.dta.protocol.data.DiReport.serializer(), c.forward().let { JsonObject(it - "binding" - "depth") })
        val report = io.yamsergey.dta.daemon.runtime.RuntimeAnswers.diFiltered(fetched, c.string("filter"))
        c.string("binding")?.let { return diBinding(report, it, (c.long("depth")?.toInt() ?: 1).also { d -> if (d !in 1..8) invalid("depth must be within 1..8, was $d") }) }
        val fields = c.strings("fields")
        io.yamsergey.dta.daemon.answers.RowFields.check(fields, DI_FIELDS, "a binding")
        fun narrowed(binding: JsonElement) = if (fields == null) binding else io.yamsergey.dta.daemon.answers.RowFields.item(binding, fields, setOf("id"))
        if (c.params["output"] == null && c.form != AnswerForm.CONCISE) {
            val whole = encode(io.yamsergey.dta.protocol.data.DiReport.serializer(), report) as JsonObject
            val shown = if (fields == null) whole else JsonObject(whole + ("graphs" to JsonArray((whole["graphs"] as? JsonArray ?: JsonArray(emptyList())).map { g ->
                io.yamsergey.dta.daemon.answers.RowFields.pick(g as JsonObject, "bindings", fields, DI_FIELDS, setOf("id"), "a binding")
            })))
            // D-237: an agent's detailed report that does not fit the bound is the overview below (every binding one line, how to open one).
            if (!c.bounded || DtaJson.encodeToString(JsonObject.serializer(), shown).toByteArray(Charsets.UTF_8).size <= io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET - io.yamsergey.dta.protocol.answers.AnswerFit.ENVELOPE) return shown
        }
        fun graphRef(g: io.yamsergey.dta.protocol.data.DiGraph) = buildJsonObject { put("framework", g.framework); put("name", g.name) }
        val graphs = JsonArray(report.graphs.map { g ->
            buildJsonObject { put("framework", g.framework); put("name", g.name); put("bindings", g.bindings.size); g.note?.let { put("note", it) } }
        })
        val note = report.note
        if (c.params["output"] != null) {
            val header = buildJsonObject {
                put("op", "runtime.di"); put("device", c.device); put("app", c.app); put("time", java.time.Instant.now().toString())
                put("graphs", graphs); note?.let { put("note", it) }
            }
            val items = report.graphs.asSequence().flatMap { g -> g.bindings.asSequence().map { b ->
                JsonObject(mapOf("graph" to graphRef(g), "binding" to narrowed(encode(io.yamsergey.dta.protocol.data.DiBinding.serializer(), b))))
            } }
            val target = try { runtimeFiles.writeLines(c.string("output"), "runtime.di", header, items) } catch (e: IllegalArgumentException) { invalid(e.message ?: "the file cannot be written") }
            return buildJsonObject {
                put("file", DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.answers.FileTarget.serializer(), target))
                put("graphs", graphs); put("bindings", report.graphs.sumOf { it.bindings.size }); note?.let { put("note", it) }
            }
        }
        val lines = JsonArray(report.graphs.flatMap { g ->
            g.bindings.map { b ->
                narrowed(buildJsonObject {
                    b.id?.let { put("id", it) }; put("type", b.type); b.kind?.let { put("kind", it) }; put("created", b.created); put("graph", g.name)
                })
            }
        })
        val answer = buildJsonObject {
            put("graphs", graphs); put("bindings", lines); note?.let { put("note", it) }
        }
        return io.yamsergey.dta.protocol.answers.AnswerFit.fit("runtime.di", answer, DI, if (c.form == AnswerForm.CONCISE) io.yamsergey.dta.protocol.answers.AnswerFit.BUDGET else io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET, c.syntax)
    }

    /** One binding in full, from the report: where it is, what it depends on and what depends on it (each as an id, type and kind to open next). */
    private fun diBinding(report: io.yamsergey.dta.protocol.data.DiReport, id: String, depth: Int = 1): JsonElement {
        val all = report.graphs.flatMap { g -> g.bindings.map { g to it } }
        val (graph, binding) = all.firstOrNull { it.second.id == id }
            ?: throw ClientException(ClientErrorCodes.NOT_FOUND, "binding $id is not in the report (the app restarted, or the id was mistyped); list the bindings again with runtime.di")
        fun ref(b: io.yamsergey.dta.protocol.data.DiBinding) = buildJsonObject { b.id?.let { put("id", it) }; put("type", b.type); b.kind?.let { put("kind", it) }; put("created", b.created) }
        return buildJsonObject {
            put("graph", buildJsonObject { put("framework", graph.framework); put("name", graph.name) })
            put("binding", encode(io.yamsergey.dta.protocol.data.DiBinding.serializer(), binding))
            // D-217 (FR-004): `depth` levels of what it depends on, each level nested under the binding that needs it.
            fun deps(of: io.yamsergey.dta.protocol.data.DiBinding, level: Int, seen: Set<String>): JsonArray = JsonArray(of.dependsOn.map { d ->
                val b = all.firstOrNull { it.second.id == d }?.second
                if (b == null) buildJsonObject { put("id", d) }
                else JsonObject(ref(b) + (if (level < depth && d !in seen && b.dependsOn.isNotEmpty()) mapOf("dependsOn" to deps(b, level + 1, seen + d)) else emptyMap()))
            })
            put("dependsOn", deps(binding, 1, setOfNotNull(binding.id)))
            put("usedBy", JsonArray(all.filter { id in it.second.dependsOn }.map { ref(it.second) }))
            graph.note?.let { put("note", it) }
        }
    }

    private suspend fun <T> rt(c: Call, method: String, s: KSerializer<T>): JsonElement = encode(s, ops.data(c.device, c.app).runtime(method, s, c.forward()))

    private fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement = DtaJson.encodeToJsonElement(serializer, value)
}
