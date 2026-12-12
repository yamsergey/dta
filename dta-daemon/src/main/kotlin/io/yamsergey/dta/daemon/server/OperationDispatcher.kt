package io.yamsergey.dta.daemon.server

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
import io.yamsergey.dta.protocol.network.ScriptStatus
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.answers.AnswerForm
import io.yamsergey.dta.protocol.layout.CaptureInfo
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
) {
    /** What one handler sees: resolved target and validated params. */
    private class Call(val serial: String?, val pkg: String?, val params: JsonObject, val kind: ClientKind? = null, val redact: Boolean = false, val key: ClientKey? = null) {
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
        fun forward(): JsonObject = JsonObject(params.filterKeys { it != "device" && it != "app" })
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
        "layout.tree" to { c -> encode(LayoutCapture.serializer(), layout(c)) },
        "network.list" to { c -> encode(NetworkPage.serializer(), ops.network(c.device, c.app, query(c.params, c.redact), c.string("view"))) },
        "network.search" to { c -> encode(io.yamsergey.dta.protocol.network.SearchPage.serializer(), ops.networkSearch(c.device, c.app, query(c.params, c.redact), c.string("view"))) },
        "network.entry" to { c -> encode(NetworkEntryDetail.serializer(), ops.networkEntry(c.device, c.app, c.required("id"), c.redact)) },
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
        "network.script.set" to { c -> encode(ScriptStatus.serializer(), ops.networkScriptSet(c.device, c.app, scriptSource(c))) },
        "network.script.clear" to { c -> buildJsonObject { put("cleared", ops.networkScriptClear(c.device, c.app)) } },
        "network.script.status" to { c -> encode(ScriptStatus.serializer(), ops.networkScriptStatus(c.device, c.app)) },
        "network.script.logs" to { c -> encode(ScriptLogPage.serializer(), ops.networkScriptLogs(c.device, c.app, c.long("since") ?: 0)) },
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
        "timeline.events" to { c ->
            // 077: a file target takes the whole range from the cursor, not one page; compact is one line per event.
            val file = c.string("output")
            val limit = c.long("limit")?.toInt() ?: 100
            val page = ops.timelineEvents(
                c.device, c.app, c.string("since"), c.long("sinceMs"),
                c.strings("sources").orEmpty().toSet(), c.strings("kinds").orEmpty().toSet(), if (file != null) Int.MAX_VALUE else limit.coerceIn(1, 500),
                c.bool("ignoreSavedFilters"), spans = c.kind != ClientKind.IDE,
            ).let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.page(it) else it }
            // Redaction is done before any line or file is made from the events.
            encode(io.yamsergey.dta.protocol.timeline.TimelinePage.serializer(), timelineShaped(page, c.bool("compact"), file))
        },
        "timeline.hidden" to { c ->
            encode(io.yamsergey.dta.protocol.timeline.TimelineHidden.serializer(), ops.timelineHidden(c.device, c.app, c.bool("ignoreSavedFilters")))
        },
        "timeline.causes" to { c ->
            val direction = when (c.string("direction")) {
                null, "causes" -> io.yamsergey.dta.protocol.timeline.ChainDirection.CAUSES
                "effects" -> io.yamsergey.dta.protocol.timeline.ChainDirection.EFFECTS
                else -> invalid("direction must be causes or effects")
            }
            try {
                encode(
                    io.yamsergey.dta.protocol.timeline.CauseChain.serializer(),
                    ops.timelineCauses(c.device, c.app, c.required("event"), direction, c.long("depth")?.toInt() ?: 8, c.bool("inferred"), c.bool("ignoreSavedFilters"))
                        .let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.chain(it) else it },
                )
            } catch (e: io.yamsergey.dta.daemon.timeline.CauseGraph.UnknownEvent) {
                notFound("event", e.id)
            }
        },
        "timeline.sequence" to { c ->
            val file = c.string("output")
            val limit = c.long("limit")?.toInt() ?: io.yamsergey.dta.daemon.timeline.SequenceBuilder.DEFAULT_LIMIT
            if (file == null && limit !in 1..io.yamsergey.dta.daemon.timeline.SequenceBuilder.MAX_LIMIT) invalid("limit must be within 1..${io.yamsergey.dta.daemon.timeline.SequenceBuilder.MAX_LIMIT}, was $limit")
            val flow = c.string("flow")
            knownFlow(flow) {
                val page = ops.timelineSequence(
                    c.device, c.app, if (file != null) Int.MAX_VALUE else limit, c.string("q"), c.long("sinceMs"), flow, c.bool("ignoreSavedFilters"), c.redact,
                    c.strings("kinds").orEmpty().toSet(), spans = c.kind != ClientKind.IDE,
                )
                encode(io.yamsergey.dta.protocol.timeline.SequencePage.serializer(), if (file != null) sequenceToFile(page, file) else page)
            }
        },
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
            encode(io.yamsergey.dta.protocol.layout.LayoutSelection.serializer(), ops.layoutSelect(c.device, c.app, c.string("mode") ?: "set", ids, c.string("at"), elements, c.client ?: "client"))
        },
        "web.devtools" to { c -> encode(io.yamsergey.dta.protocol.web.WebDevtools.serializer(), ops.webDevtools(c.device, c.app)) },
        "state.current" to { c -> encode(io.yamsergey.dta.protocol.timeline.CurrentState.serializer(), ops.stateCurrent(c.device, c.app).let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.current(it) else it }) },
        "state.graph" to { c ->
            encode(io.yamsergey.dta.protocol.timeline.StateGraph.serializer(), ops.stateGraph(c.device, c.app, c.strings("facets"), c.long("minHoldMs") ?: 0, c.bool("inferred")).let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.graph(it) else it })
        },
        "state.path" to { c ->
            encode(io.yamsergey.dta.protocol.timeline.StatePath.serializer(), ops.statePath(c.device, c.app, c.required("from"), c.string("to"), c.strings("facets")).let { if (c.redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.path(it) else it })
        },
        "links.list" to { c -> encode(NetworkPage.serializer(), ops.network(c.device, c.app, linksQuery(c.params, c.redact))) },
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
            else encode(io.yamsergey.dta.protocol.data.ProtoContent.serializer(), proto)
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
        "runtime.viewmodel" to { c -> rtMasked(c, "runtime_viewmodel", io.yamsergey.dta.protocol.data.ViewModelPart.serializer(), io.yamsergey.dta.protocol.data.ValueRedaction::viewModelPart) },
        "runtime.vm.set" to { c -> rt(c, "runtime_vm_set", io.yamsergey.dta.protocol.data.DataWriteResult.serializer()) },
        "runtime.saved.set" to { c -> rt(c, "runtime_saved_set", io.yamsergey.dta.protocol.data.DataWriteResult.serializer()) },
        "runtime.memory" to { c -> rt(c, "runtime_memory", io.yamsergey.dta.protocol.data.MemoryState.serializer()) },
        "runtime.threads" to { c -> rt(c, "runtime_threads", io.yamsergey.dta.protocol.data.ThreadList.serializer()) },
        "runtime.di" to { c -> rt(c, "runtime_di", io.yamsergey.dta.protocol.data.DiReport.serializer()) },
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
            encode(io.yamsergey.dta.protocol.data.HeapFieldsAnswer.serializer(), heapArgs { heap.fields(c.app, heapSidekick(c), c.long("instance") ?: invalid("give instance"), c.bool("values"), c.redact) })
        },
        "runtime.invoke" to { c -> rt(c, "runtime_invoke", io.yamsergey.dta.protocol.data.InvokeResult.serializer()) },
        "network.mapping.list" to { c -> encode(ListSerializer(BodyMapping.serializer()), ops.networkMappings(c.app)) },
        "network.mapping.remove" to { c ->
            val id = c.required("id")
            if (!ops.networkMappingRemove(c.app, id)) notFound("mapping", id)
            buildJsonObject { put("removed", id) }
        },
    )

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
            handler(Call(resolution.serial, resolution.pkg, own, client, redact, key ?: ClientKey.of(client, "direct", null)))
        } catch (e: kotlinx.coroutines.CancellationException) {
            // D-114 (071 FR-008): a cancelled call is the server's to answer (CANCELLED); only a superseded view has its own code.
            throw if (e is io.yamsergey.dta.daemon.network.HostIndex.SupersededException) translate(e, resolution.pkg) else e
        } catch (e: Exception) {
            throw translate(e, resolution.pkg)
        }
        return Selected(resolution.statement, if (agent && method in REDACTING) statedForAgents(result, redact) else result)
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
    private fun sequenceToFile(page: io.yamsergey.dta.protocol.timeline.SequencePage, file: String): io.yamsergey.dta.protocol.timeline.SequencePage {
        val header = encode(io.yamsergey.dta.protocol.timeline.SequencePage.serializer(), page.copy(steps = emptyList())) as JsonObject
        val steps = page.steps.asSequence().map { DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.timeline.SequenceStep.serializer(), it) }
        return page.copy(steps = emptyList(), file = answerFiles.writeLines(file, "timeline.sequence", header, steps))
    }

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
            return if (matched.matches.isNullOrEmpty()) matched.copy(how = nothingMatched(c, filter)) else matched
        }
        val taken = Instant.now()
        // The fallback's nodes carry no stable ids: nothing to open, so it is always whole.
        val keep = c.pkg != null && capture.source != CaptureSource.UIAUTOMATOR
        if (keep) captures.put(key, c.device, c.pkg!!, capture.copy(screenImage = null, screenWindows = null), taken.toEpochMilli())
        val info = CaptureInfo(taken.truncatedTo(ChronoUnit.MILLIS).toString())
        val answer = if (keep && (c.form == AnswerForm.CONCISE || depth != null)) LayoutOverview.overview(capture, depth, packages) else LayoutOverview.whole(capture, packages)
        return answer.copy(capture = info)
    }

    private fun openNode(c: Call, key: ClientKey, node: Long, depth: Int?, packages: List<String>?): LayoutCapture {
        val pkg = c.pkg ?: invalid("node opens a part of your last capture of an app; name the app (the app parameter) or call layout.tree for a new overview")
        val taken = captures.get(key, c.device, pkg)
            ?: throw ClientException(ClientErrorCodes.NOT_FOUND, "node $node: you have no capture of $pkg to open it in (you took none, or its app process ended or restarted since); call layout.tree for a new overview")
        val opened = LayoutOverview.open(taken.capture, node, depth, packages)
            ?: throw ClientException(ClientErrorCodes.NOT_FOUND, "node $node is not in your last capture of $pkg (taken ${LocalTime.ofInstant(Instant.ofEpochMilli(taken.takenAt), ZoneId.systemDefault()).withNano(0)}); call layout.tree for a new overview")
        return opened.copy(capture = CaptureInfo(Instant.ofEpochMilli(taken.takenAt).toString()))
    }

    /** A filter that found nothing says what was searched (an empty list alone reads as a failure). */
    private fun nothingMatched(c: Call, filter: LayoutFilter): String {
        val searched = listOfNotNull(
            filter.text?.let { "text=\"$it\"" }, filter.type?.let { "type=$it" }, filter.resourceId?.let { "resourceId=$it" }, filter.rootId?.let { "under node $it" },
        ).joinToString(", ")
        return "no node matched $searched in the windows of ${c.pkg ?: "the screen"}; loosen the filter, or call layout.tree without one for an overview"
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
        is io.yamsergey.dta.daemon.adb.AppNotRunningException -> ClientException(
            ClientErrorCodes.NOT_AVAILABLE,
            "${e.message}; DTA works only in apps built with DTA inside.",
            unavailable("connection", e.message ?: "app not running"),
        )
        // The app has DTA, of another version: say that and the remedy, not "is it built with DTA?" (spec 001 FR-003).
        is io.yamsergey.dta.daemon.connection.VersionIncompatibleException -> ClientException(
            ClientErrorCodes.NOT_AVAILABLE,
            e.message ?: "incompatible sidekick version",
            unavailable("connection", e.message ?: "incompatible sidekick version"),
        )
        is ConnectException -> ClientException(
            ClientErrorCodes.NOT_AVAILABLE,
            "Cannot reach DTA inside ${pkg ?: "the app"}: ${e.message}. Is the app running and built with DTA?",
            unavailable("connection", e.message ?: "unreachable"),
        )
        is ConnectionLostException, is RequestTimeoutException ->
            ClientException(ClientErrorCodes.NOT_AVAILABLE, e.message ?: "app connection lost", unavailable("connection", e.message ?: "lost"))
        // 070: not a failure: a newer query of the same view replaced this one.
        is io.yamsergey.dta.daemon.network.HostIndex.SupersededException -> ClientException(ClientErrorCodes.SUPERSEDED, e.message ?: "superseded")
        is AdbUnavailableException -> ClientException(ClientErrorCodes.NOT_AVAILABLE, e.message ?: "adb not available", unavailable("adb", e.message ?: "not found"))
        else -> ClientException(ErrorCodes.INTERNAL, "${e.javaClass.simpleName}: ${e.message?.lineSequence()?.firstOrNull() ?: "internal error"}")
    }

    private fun unavailable(capability: String, reason: String) = buildJsonObject { put("capability", capability); put("reason", reason) }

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
        override suspend fun fields(instance: Long, values: Boolean) = data.runtime(
            "runtime_heap_fields", io.yamsergey.dta.protocol.data.HeapFieldsRead.serializer(),
            buildJsonObject { put("instance", instance); put("values", values) },
        )
        override suspend fun walk(maxPauseMs: Long, gc: Boolean, timeout: kotlin.time.Duration) = data.runtime(
            "runtime_heap_walk", io.yamsergey.dta.protocol.data.HeapWalk.serializer(),
            buildJsonObject { put("maxPauseMs", maxPauseMs); put("gc", gc) },
            timeout,
        )
    }

    companion object {
        /** The operations whose answers carry secrets: to an agent kind they carry a redaction statement (feature 072). */
        private val REDACTING = setOf(
            "network.list", "network.search", "network.entry", "network.body", "network.export", "links.list", "links.entry",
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
        val raw = ops.data(c.device, c.app).runtime("runtime_viewmodels", io.yamsergey.dta.protocol.data.ViewModelList.serializer(), forward)
        val (list, info) = if (c.redact) io.yamsergey.dta.protocol.data.ValueRedaction.viewModels(raw) else raw to null
        val redaction = info?.let { DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.RedactionInfo.serializer(), it) }
        if (file) {
            val header = buildJsonObject { put("op", "runtime.viewmodels"); put("device", c.device); put("app", c.app); put("time", java.time.Instant.now().toString()) }
            return try {
                io.yamsergey.dta.daemon.runtime.RuntimeAnswers.viewModelsFile(runtimeFiles, c.string("output"), header, list, redaction?.let { buildJsonObject { put("redaction", it) } } ?: JsonObject(emptyMap()))
            } catch (e: IllegalArgumentException) { invalid(e.message ?: "the file cannot be written") }
        }
        return io.yamsergey.dta.daemon.runtime.RuntimeAnswers.viewModels(list, c.strings("fields"), c.string("filter"), redaction)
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
        return io.yamsergey.dta.daemon.runtime.RuntimeAnswers.heapInstances(answer, c.strings("fields"))
    }

    private val runtimeFiles = io.yamsergey.dta.daemon.files.AnswerFile()

    private fun withRedaction(answer: JsonElement, info: io.yamsergey.dta.protocol.network.RedactionInfo): JsonElement =
        JsonObject((answer as JsonObject) + ("redaction" to DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.RedactionInfo.serializer(), info)))

    /** 077 F1: a runtime read whose values are masked for agents (the plugin's connection reads them as they are). */
    private suspend fun <T> rtMasked(c: Call, method: String, s: KSerializer<T>, mask: (T) -> Pair<T, io.yamsergey.dta.protocol.network.RedactionInfo>): JsonElement {
        val value = ops.data(c.device, c.app).runtime(method, s, c.forward())
        if (!c.redact) return encode(s, value)
        val (masked, info) = mask(value)
        return withRedaction(encode(s, masked), info)
    }

    /** 077 F1: rows masked for agents; `output` writes the whole (masked) result as JSON Lines, one row a line. */
    private suspend fun dbQuery(c: Call): JsonElement {
        val page = ops.data(c.device, c.app).query(JsonObject(c.forward().filterKeys { it != "output" && it != "fields" }))
        val (shown, info) = if (c.redact) io.yamsergey.dta.protocol.data.ValueRedaction.query(page) else page to null
        val answer = encode(io.yamsergey.dta.protocol.data.QueryPage.serializer(), shown)
        val withInfo = info?.let { withRedaction(answer, it) } ?: answer
        if (c.params["output"] == null) return withInfo
        val header = buildJsonObject {
            put("op", "data.db.query"); put("device", c.device); put("app", c.app); put("time", java.time.Instant.now().toString())
            put("store", shown.store); put("columns", kotlinx.serialization.json.JsonArray(shown.columns.map { JsonPrimitive(it) })); shown.total?.let { put("total", it) }
            info?.let { put("redaction", DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.RedactionInfo.serializer(), it)) }
        }
        val target = try {
            runtimeFiles.writeLines(c.string("output"), "data.db.query", header, shown.rows.asSequence().map { row -> encode(ListSerializer(io.yamsergey.dta.protocol.data.Cell.serializer()), row) })
        } catch (e: IllegalArgumentException) { invalid(e.message ?: "the file cannot be written") }
        return buildJsonObject {
            put("file", DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.answers.FileTarget.serializer(), target))
            put("store", shown.store); put("columns", kotlinx.serialization.json.JsonArray(shown.columns.map { JsonPrimitive(it) }))
            shown.total?.let { put("total", it) }
            (withInfo as JsonObject)["redaction"]?.let { put("redaction", it) }
        }
    }

    /** 077 F1: for agents with masking on, a text file is one masked value, a binary file is not given, in the answer or in `output`. */
    private suspend fun filesRead(c: Call): JsonElement {
        val data = ops.data(c.device, c.app)
        val path = c.required("path")
        if (!c.redact) return encode(io.yamsergey.dta.protocol.data.FileContent.serializer(), data.filesRead(path, c.string("output")))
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
            io.yamsergey.dta.protocol.data.FileContent(path, target.sizeBytes, output = target.path, sha256 = target.sha256)
        }
        return withRedaction(encode(io.yamsergey.dta.protocol.data.FileContent.serializer(), shown), info)
    }

    private suspend fun <T> rt(c: Call, method: String, s: KSerializer<T>): JsonElement = encode(s, ops.data(c.device, c.app).runtime(method, s, c.forward()))

    private fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement = DtaJson.encodeToJsonElement(serializer, value)
}
