package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.protocol.network.find
import kotlinx.coroutines.flow.onSubscription
import io.yamsergey.dta.daemon.connection.ConnectException
import io.yamsergey.dta.daemon.connection.SidekickRpcException
import io.yamsergey.dta.daemon.network.BodyNotDecodedException
import io.yamsergey.dta.daemon.network.BodyOutput
import io.yamsergey.dta.daemon.network.BodyResult
import io.yamsergey.dta.daemon.network.proto.BodyMapping
import io.yamsergey.dta.daemon.network.proto.BodyMappingSpec
import io.yamsergey.dta.daemon.network.proto.MappingPart
import io.yamsergey.dta.daemon.network.proto.SchemaInput
import io.yamsergey.dta.daemon.network.proto.SchemaSet
import io.yamsergey.dta.daemon.network.proto.SchemaSource
import io.yamsergey.dta.protocol.layout.CaptureSource
import io.yamsergey.dta.protocol.layout.DetailLevel
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.LayoutFilter
import io.yamsergey.dta.protocol.layout.Screen
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.ClearResult
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.DecodingInfo
import io.yamsergey.dta.protocol.network.DecodingOutcome
import io.yamsergey.dta.protocol.network.EntryKind
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.NetworkEntryEvent
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.Order
import io.yamsergey.dta.protocol.network.ScriptLogPage
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptList
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.ops.AppInfo
import io.yamsergey.dta.protocol.ops.AppList
import io.yamsergey.dta.protocol.ops.Catalog
import io.yamsergey.dta.protocol.ops.ClientErrorCodes
import io.yamsergey.dta.protocol.ops.DeviceInfo
import io.yamsergey.dta.protocol.rpc.ErrorCodes
import io.yamsergey.dta.protocol.rpc.IdentityReport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

open class FakeOperations : DaemonOperations {
    val calls = mutableListOf<String>()
    var lastQuery: NetworkQuery? = null
    /** What the last entry and body reads were asked about redaction. */
    var lastEntryRedact: Boolean? = null
    var lastBodyRedact: Boolean? = null
    var lastLayout: Triple<String?, LayoutFilter?, DetailLevel>? = null
    var lastBody: Pair<BodyPart, BodyOutput>? = null
    var lastSchemaInput: SchemaInput? = null
    var lastMapping: BodyMappingSpec? = null
    var bodyFailure: Exception? = null
    var entryFailure: Exception? = null
    var entryKind: EntryKind = EntryKind.HTTP

    var deviceList = listOf(DeviceInfo("emulator-5554", "online", "Pixel 8"))
    val appEventFlow = kotlinx.coroutines.flow.MutableSharedFlow<io.yamsergey.dta.protocol.ops.AppConnectionEvent>(extraBufferCapacity = 100)
    override fun devices() = deviceList
    /** Every device's events, unfiltered: the server must filter by what the client watches. */
    override fun appEvents(serial: String?): Flow<io.yamsergey.dta.protocol.ops.AppConnectionEvent> = appEventFlow
    override fun apps(serial: String) = AppList(serial, "com.example.shop", listOf(AppInfo("com.example.shop", true)))
    override suspend fun capabilityReport(serial: String, pkg: String) = IdentityReport(1, "0.1.0", pkg, emptyList()).also { calls += "capability" }
    var lastScreen: io.yamsergey.dta.daemon.layout.ScreenRequest? = null
    /** 079: runs inside a layout call (a read in flight); tests hang or fail it. */
    @Volatile var layoutHook: suspend () -> Unit = {}
    /** 079: the apps Android froze (what the scan says). */
    @Volatile var pausedApps: Set<String> = emptySet()
    override fun isPaused(serial: String, pkg: String) = pkg in pausedApps
    override suspend fun layout(serial: String, pkg: String?, filters: LayoutFilter?, detail: DetailLevel, frameworkFrames: Boolean, screen: io.yamsergey.dta.daemon.layout.ScreenRequest?): LayoutCapture {
        lastLayout = Triple(pkg, filters, detail)
        lastScreen = screen
        layoutHook()
        return LayoutCapture(Screen(1080, 2400, 2.6f), CaptureSource.SIDEKICK, emptyList())
    }
    /** The current process's entries a watch with history=current replays; [duringHistory] runs while it is read. */
    var history: List<io.yamsergey.dta.protocol.network.NetworkEntry> = emptyList()
    var duringHistory: suspend () -> Unit = {}
    /** D-079: what a replay with the archive switch reads (every run); null: as without it. */
    var archiveHistory: List<io.yamsergey.dta.protocol.network.NetworkEntry>? = null
    var searchQuery: NetworkQuery? = null
    override suspend fun networkSearch(serial: String, pkg: String, query: NetworkQuery) =
        io.yamsergey.dta.protocol.network.SearchPage(searchEntries).also { searchQuery = query }
    var searchEntries: List<io.yamsergey.dta.protocol.network.EntryHits> = emptyList()
    var scriptLogLines: List<io.yamsergey.dta.protocol.network.ScriptLogLine> = emptyList()
    /** Feature 071: the walk a streamed search runs here, and the runner it runs on. */
    val searches = io.yamsergey.dta.daemon.network.SearchRunner()
    var findWalk: (io.yamsergey.dta.protocol.network.PatternStop, (io.yamsergey.dta.protocol.network.FoundItem) -> Unit) -> io.yamsergey.dta.protocol.network.FindEnd = { _, _ -> io.yamsergey.dta.protocol.network.FindEnd(null, null) }
    var findQuery: NetworkQuery? = null
    override suspend fun networkFind(
        serial: String, pkg: String, query: NetworkQuery, limit: Int?,
        credit: io.yamsergey.dta.daemon.network.Credit,
        waitingAt: suspend (Int) -> Unit,
        started: suspend (io.yamsergey.dta.protocol.network.HistoryScope, io.yamsergey.dta.protocol.network.SavedFiltersApplied?) -> Unit,
        send: suspend (List<io.yamsergey.dta.protocol.network.FoundItem>) -> Unit,
    ): io.yamsergey.dta.daemon.DtaDaemon.FindResult {
        findQuery = query
        val scope = io.yamsergey.dta.protocol.network.HistoryScope(archive = query.archive, entries = 3, run = io.yamsergey.dta.protocol.network.ScopeRun("r1", 3))
        val end = io.yamsergey.dta.daemon.network.FindPipeline.run(searches, credit, waitingAt, findWalk, admitted = { started(scope, null) }, send = send)
        return io.yamsergey.dta.daemon.DtaDaemon.FindResult(end, scope, null, null)
    }

    /** Feature 071: a paged call that waits until cancelled when its line says so; [cancelledCalls] counts them. */
    val cancelledCalls = java.util.concurrent.atomic.AtomicInteger()

    override suspend fun network(serial: String, pkg: String, query: NetworkQuery): NetworkPage {
        lastQuery = query
        if (query.q == "superseded") throw io.yamsergey.dta.daemon.network.HostIndex.SupersededException("v")
        if (query.q == "wait-forever") try { kotlinx.coroutines.awaitCancellation() } finally { cancelledCalls.incrementAndGet() }
        archiveHistory?.takeIf { query.archive && query.filter?.runs != io.yamsergey.dta.protocol.network.RunScope.CURRENT }?.let {
            return NetworkPage(it, coverage = io.yamsergey.dta.protocol.network.Coverage(searched = it.size, stored = it.size, persisted = true))
        }
        if (withholdBodies || query.filter?.runs == io.yamsergey.dta.protocol.network.RunScope.CURRENT) {
            duringHistory()
            return NetworkPage(history, coverage = io.yamsergey.dta.protocol.network.Coverage(searched = history.size, stored = history.size, persisted = true))
        }
        return NetworkPage(emptyList(), coverage = io.yamsergey.dta.protocol.network.Coverage(searched = 0, stored = 0, persisted = true))
    }
    override suspend fun networkEntry(serial: String, pkg: String, id: String, redact: Boolean): NetworkEntryDetail {
        lastEntryRedact = redact
        entryFailure?.let { throw it }
        if (withholdBodies) history.firstOrNull { it.id == id }?.let { return NetworkEntryDetail(it) }
        val entry = if (entryKind == EntryKind.WS_MESSAGE) {
            WsMessageEntry(id, "r1-1", 1, "okhttp3-ws", connectionId = "r1-1:1", direction = Direction.IN, opcode = MessageOpcode.TEXT, payload = BodyInfo(BodyPart.MESSAGE, 2, completeness = Completeness.COMPLETE))
        } else {
            HttpEntry(id, "r1-1", 1, "okhttp3", method = "GET", url = "https://api.example.com/", state = HttpState.COMPLETE, status = 200)
        }
        return NetworkEntryDetail(entry)
    }
    override suspend fun networkBody(serial: String, pkg: String, id: String, part: BodyPart, output: BodyOutput, redact: Boolean): BodyResult {
        lastBodyRedact = redact
        bodyFailure?.let { throw it }
        lastBody = part to output
        if (redact && withholdBodies) return BodyResult(
            BodyInfo(part, 2, binary = true, completeness = Completeness.COMPLETE), bytes = 0,
            redaction = io.yamsergey.dta.protocol.network.RedactionInfo(withheld = listOf("entry $id ${part.name.lowercase()} body (binary)")),
            note = "withheld: it cannot be redacted",
        )
        return BodyResult(BodyInfo(part, 2, binary = false, completeness = Completeness.COMPLETE), text = "{}", bytes = 2)
    }
    override suspend fun networkClear(serial: String, pkg: String) = ClearResult(3, 1)
    /** D-111: with redaction on, a body is withheld (it cannot be redacted) and no bytes are written. */
    var withholdBodies = false
    var historySet: Pair<Long?, Long?>? = null
    override suspend fun networkHistory(serial: String, pkg: String) =
        io.yamsergey.dta.protocol.network.HistorySummary(archive = io.yamsergey.dta.protocol.network.ArchiveHistory(5, 50))
    override suspend fun networkHistorySet(serial: String, pkg: String, keepBytes: Long?, warnBytes: Long?) =
        io.yamsergey.dta.protocol.network.HistorySettings(keepBytes ?: 1, warnBytes ?: 2).also { historySet = keepBytes to warnBytes }
    val events = kotlinx.coroutines.flow.MutableSharedFlow<NetworkEntryEvent>(extraBufferCapacity = 10_000)

    /** Feature 071: live decisions here (null: none); a view named "stuck" runs a runaway pattern on entry "slow". */
    var decides = false
    val decisionsStopped = java.util.concurrent.atomic.AtomicInteger()
    override fun networkDecide(serial: String, pkg: String, view: String, query: NetworkQuery, entry: io.yamsergey.dta.protocol.network.NetworkEntry, stop: io.yamsergey.dta.protocol.network.PatternStop, socketUrl: (String) -> String?): Pair<io.yamsergey.dta.protocol.network.EntryDecision, Boolean>? {
        if (!decides) return null
        if (view.endsWith("stuck") && entry.id == "slow") {
            try {
                io.yamsergey.dta.protocol.network.BodyPattern.find(java.util.regex.Pattern.compile("(x+x+)+y"), "x".repeat(1 shl 20)) { if (stop.stopped()) throw io.yamsergey.dta.protocol.network.SearchStoppedException() }
            } catch (e: io.yamsergey.dta.protocol.network.SearchStoppedException) {
                decisionsStopped.incrementAndGet(); throw e
            }
        }
        return io.yamsergey.dta.protocol.network.EntryDecision(true) to false
    }
    /** D-079: the app's current run (null: not known); the scope a watch states. */
    var currentRun: String? = null
    override fun networkCurrentRun(serial: String, pkg: String) = currentRun
    override suspend fun networkScope(serial: String, pkg: String, query: NetworkQuery) =
        currentRun?.let { io.yamsergey.dta.protocol.network.HistoryScope(query.archive, if (query.archive) 4 else 2, outside = if (query.archive) null else 2) }
    override fun networkEvents(serial: String, pkg: String, onSubscribed: suspend () -> Unit): Flow<NetworkEntryEvent> =
        events.onSubscription { onSubscribed() }
    open override suspend fun networkScriptSet(serial: String, pkg: String, source: String, name: String, origin: io.yamsergey.dta.protocol.network.ScriptOrigin, id: String?) =
        ScriptInfo(id = id ?: "s1", name = name, origin = origin).also { calls += "script:$source"; calls += "script-name:$name:${origin.name}:${id ?: "-"}" }
    open override suspend fun networkScriptList(serial: String, pkg: String) = ScriptList(listOf(ScriptInfo("s1", "one")), listOf("s1"))
    open override suspend fun networkScriptStatus(serial: String, pkg: String, id: String) = ScriptInfo(id, "one", source = "src")
    override suspend fun networkScriptEnable(serial: String, pkg: String, id: String, on: Boolean) = ScriptInfo(id, "one", enabled = on).also { calls += "script-enable:$id:$on" }
    override suspend fun networkScriptRemove(serial: String, pkg: String, id: String) = true.also { calls += "script-remove:$id" }
    override suspend fun networkScriptClear(serial: String, pkg: String, origin: io.yamsergey.dta.protocol.network.ScriptOrigin?) = 2.also { calls += "script-clear:${origin ?: "all"}" }
    open override suspend fun networkScriptLogs(serial: String, pkg: String, since: Long, id: String?) = ScriptLogPage(scriptLogLines.filter { it.seq >= since }, next = (scriptLogLines.lastOrNull()?.seq?.plus(1)) ?: since)
    override suspend fun networkWsPush(serial: String, pkg: String, connection: String?, text: String?, base64: String?, waitMs: Long?) =
        io.yamsergey.dta.protocol.network.WsPushResult("r1-1:9", connection ?: "r1-1:4", io.yamsergey.dta.protocol.network.InjectionDelivery.READING_THREAD, 3)
            .also { calls += "push:$connection|$text|$base64|$waitMs" }
    override fun networkSchemaAdd(pkg: String, name: String, input: SchemaInput): SchemaSet {
        lastSchemaInput = input
        return SchemaSet(name, SchemaSource.PROTO_SOURCES, emptyList(), emptyList(), 0)
    }
    override fun networkSchemas(pkg: String) = emptyList<SchemaSet>()
    override fun networkSchemaRemove(pkg: String, name: String) = emptyList<BodyMapping>()
    override fun networkMappingAdd(pkg: String, mapping: BodyMappingSpec): BodyMapping {
        lastMapping = mapping
        return BodyMapping("m1", mapping.urlPattern, mapping.part, mapping.schema, mapping.type)
    }
    override fun networkMappings(pkg: String) = emptyList<BodyMapping>()
    override fun networkMappingRemove(pkg: String, id: String) = id == "m1"
    override fun networkFormatAdd(pkg: String, spec: io.yamsergey.dta.protocol.network.FormatRuleSpec) = spec.toRule("f1", 1)
    override fun networkFormats(pkg: String) = emptyList<io.yamsergey.dta.protocol.network.FormatRule>()
    override fun networkFormatRemove(pkg: String, id: String) = id == "f1"
    override fun networkFilters(pkg: String) = io.yamsergey.dta.protocol.network.SavedFilters(saved = listOf("-url:/health"))
    override fun networkFiltersAdd(pkg: String, words: String) = io.yamsergey.dta.protocol.network.SavedFilters(saved = listOf(words))
    override fun networkFiltersRemove(pkg: String, word: String) = word == "-url:/health"
    override suspend fun networkFormatTest(serial: String, pkg: String, spec: io.yamsergey.dta.protocol.network.FormatRuleSpec, connection: String?) =
        io.yamsergey.dta.protocol.network.FormatTestResult(0, 0, emptyList(), emptyList())
    override fun networkSchemaSync(pkg: String, origin: io.yamsergey.dta.daemon.network.proto.SchemaOrigin, files: Map<String, String>, mappings: List<io.yamsergey.dta.daemon.network.proto.DerivedMapping>, notes: List<String>) =
        io.yamsergey.dta.daemon.network.proto.SyncResult(notes = notes + "synced ${files.size} files")
    override suspend fun linksOpen(serial: String, uri: String, pkg: String?, only: Boolean) =
        io.yamsergey.dta.protocol.network.LinkOpenResult(io.yamsergey.dta.protocol.network.LinkOpenOutcome.NOT_HANDLED, reason = "fake")
    override fun linksVerification(serial: String, pkg: String) = io.yamsergey.dta.protocol.network.AppLinksState(available = true)
    var lastTimeline: List<Any?>? = null
    /** What timeline answers carry (empty unless a test fills it). */
    var timelineEvents: List<io.yamsergey.dta.protocol.timeline.TimelineEvent> = emptyList()
    var currentFacets: List<io.yamsergey.dta.protocol.timeline.FacetValue> = emptyList()
    override suspend fun timelineEvents(serial: String, pkg: String, since: String?, sinceMs: Long?, sources: Set<String>, kinds: Set<String>, limit: Int, ignoreSavedFilters: Boolean, spans: Boolean): io.yamsergey.dta.protocol.timeline.TimelinePage {
        calls += "timelineEvents"
        lastTimeline = listOf(since, sinceMs, sources, kinds, limit, ignoreSavedFilters)
        return io.yamsergey.dta.protocol.timeline.TimelinePage(timelineEvents, next = "s:0")
    }
    override fun layoutSignal(serial: String, pkg: String) = kotlinx.coroutines.flow.emptyFlow<io.yamsergey.dta.daemon.layout.LayoutSignalWatch.Update>()
    override fun timelineWatch(serial: String, pkg: String, history: Boolean, sources: Set<String>, kinds: Set<String>, ignoreSavedFilters: Boolean) =
        kotlinx.coroutines.flow.flow<io.yamsergey.dta.daemon.timeline.TimelineWatchItem> {
            timelineEvents.forEach { emit(io.yamsergey.dta.daemon.timeline.TimelineWatchItem.Event(it)) }
            kotlinx.coroutines.awaitCancellation()
        }
    var sequence = io.yamsergey.dta.protocol.timeline.SequencePage(emptyList(), 0, emptyList())
    override suspend fun timelineHidden(serial: String, pkg: String, ignoreSavedFilters: Boolean): io.yamsergey.dta.protocol.timeline.TimelineHidden {
        calls += "timelineHidden"
        lastTimeline = listOf(ignoreSavedFilters)
        return io.yamsergey.dta.protocol.timeline.TimelineHidden()
    }
    override suspend fun timelineSequence(serial: String, pkg: String, limit: Int, q: String?, sinceMs: Long?, flow: String?, ignoreSavedFilters: Boolean, redact: Boolean, kinds: Set<String>, spans: Boolean): io.yamsergey.dta.protocol.timeline.SequencePage {
        calls += "timelineSequence"
        lastTimeline = listOf(limit, q, sinceMs, flow) + listOfNotNull(ignoreSavedFilters.takeIf { it }) + listOfNotNull("redact".takeIf { redact })
        if (flow == "gone") throw io.yamsergey.dta.daemon.timeline.FlowStore.UnknownFlow(flow)
        return sequence
    }
    private val aFlow = io.yamsergey.dta.protocol.timeline.Flow("f1", "Buy ACME", startMs = 5)
    override suspend fun timelineFlowStart(serial: String, pkg: String, name: String?) = io.yamsergey.dta.protocol.timeline.FlowStarted(aFlow.copy(name = name ?: "Flow 1"))
    override suspend fun timelineFlowEnd(serial: String, pkg: String) = aFlow.copy(endMs = 9)
    override suspend fun timelineFlowList(serial: String, pkg: String) = io.yamsergey.dta.protocol.timeline.FlowList(listOf(io.yamsergey.dta.protocol.timeline.SequenceFlow(aFlow, 2)))
    override fun timelineFlowRename(serial: String, pkg: String, flow: String, name: String): io.yamsergey.dta.protocol.timeline.Flow {
        if (flow == "gone") throw io.yamsergey.dta.daemon.timeline.FlowStore.UnknownFlow(flow)
        return aFlow.copy(name = name)
    }
    override fun timelineFlowRemove(serial: String, pkg: String, flow: String): io.yamsergey.dta.protocol.timeline.Flow {
        if (flow == "gone") throw io.yamsergey.dta.daemon.timeline.FlowStore.UnknownFlow(flow)
        return aFlow
    }
    override suspend fun timelineCauses(serial: String, pkg: String, event: String, direction: io.yamsergey.dta.protocol.timeline.ChainDirection, depth: Int, inferred: Boolean, ignoreSavedFilters: Boolean): io.yamsergey.dta.protocol.timeline.CauseChain {
        calls += "timelineCauses"
        lastTimeline = listOf(event, direction, depth, inferred, ignoreSavedFilters)
        if (event == "gone") throw io.yamsergey.dta.daemon.timeline.CauseGraph.UnknownEvent(event, evicted = true)
        val root = timelineEvents.firstOrNull { it.id == event } ?: io.yamsergey.dta.protocol.timeline.TimelineEvent(event, 1, 1, 1, "ui", "ui/toast")
        return io.yamsergey.dta.protocol.timeline.CauseChain(root, direction, listOf(root), emptyList())
    }
    override suspend fun stateCurrent(serial: String, pkg: String): io.yamsergey.dta.protocol.timeline.CurrentState {
        calls += "stateCurrent"
        return io.yamsergey.dta.protocol.timeline.CurrentState(currentFacets, emptyList())
    }
    override suspend fun stateGraph(serial: String, pkg: String, facets: List<String>?, minHoldMs: Long, inferred: Boolean): io.yamsergey.dta.protocol.timeline.StateGraph {
        calls += "stateGraph"
        lastTimeline = listOf(facets, minHoldMs, inferred)
        return io.yamsergey.dta.protocol.timeline.StateGraph(
            facets.orEmpty(),
            nodes = currentFacets.map { f -> io.yamsergey.dta.protocol.timeline.StateNode(io.yamsergey.dta.protocol.timeline.StateRef("s-${f.name}", mapOf(f.name to f.value), f.value ?: "—"), 1, 1) },
            transitions = emptyList(), window = io.yamsergey.dta.protocol.timeline.GraphWindow(0, 0),
        )
    }
    override suspend fun statePath(serial: String, pkg: String, from: String, to: String?, facets: List<String>?): io.yamsergey.dta.protocol.timeline.StatePath {
        calls += "statePath"
        val steps = timelineEvents.flatMap { it.causes }.map { io.yamsergey.dta.protocol.timeline.Transition(from, to ?: "", 1, emptyList(), causes = listOf(it)) }
        return io.yamsergey.dta.protocol.timeline.StatePath(from, to ?: "", steps, found = steps.isNotEmpty())
    }
    override fun archiveList() = io.yamsergey.dta.protocol.network.ArchiveListing(emptyList(), 0)
    var timelineOn = false
    override suspend fun timelineEnabled(serial: String, pkg: String, on: Boolean?): io.yamsergey.dta.protocol.timeline.TimelineSwitch {
        calls += "timelineEnabled $pkg $on"
        on?.let { timelineOn = it }
        return io.yamsergey.dta.protocol.timeline.TimelineSwitch(timelineOn, timelineOn)
    }
    /** 077: the app's sidekick for `data.*` and `runtime.*`; none by default. */
    var sidekick: FakeSidekick? = null
    override fun data(serial: String, pkg: String): io.yamsergey.dta.daemon.data.DataService = sidekick?.let { app ->
        io.yamsergey.dta.daemon.data.DataService(pkg, io.yamsergey.dta.daemon.network.proto.SchemaRegistry(Files.createTempDirectory("schemas").toFile())) { app }
    } ?: throw UnsupportedOperationException("app data")

    // Feature 060: browser capture switches kept in memory.
    var webSwitch = io.yamsergey.dta.protocol.web.WebSwitch(webview = false, customTabs = false)
    override suspend fun webCapture(serial: String, pkg: String, webview: Boolean?, customTabs: Boolean?): io.yamsergey.dta.protocol.web.WebSwitch {
        webSwitch = webSwitch.copy(webview = webview ?: webSwitch.webview, customTabs = customTabs ?: webSwitch.customTabs)
        return webSwitch
    }
    override suspend fun webStatus(serial: String, pkg: String) = io.yamsergey.dta.protocol.web.WebStatus(
        io.yamsergey.dta.protocol.web.WebSourceStatus(if (webSwitch.webview) "waiting" else "off"),
        io.yamsergey.dta.protocol.web.WebSourceStatus(if (webSwitch.customTabs) "waiting" else "off"),
        switch = webSwitch,
    )
    override suspend fun webReload(serial: String, pkg: String, page: String) = false
    override suspend fun webDevtools(serial: String, pkg: String) = io.yamsergey.dta.protocol.web.WebDevtools(emptyList(), "no WebView")
    /** Feature 055: the selection as the daemon keeps it; elements only (ids and points need a capture). */
    val selections = io.yamsergey.dta.daemon.layout.SelectionStore()
    override suspend fun layoutSelection(serial: String, pkg: String, fresh: Boolean) = selections.read(serial, pkg)
    override suspend fun layoutSelect(serial: String, pkg: String, mode: String, ids: List<Long>, at: String?, elements: List<io.yamsergey.dta.protocol.layout.SelectedElement>, by: String) =
        selections.change(serial, pkg, mode, elements, by)
    override fun scriptChanges(serial: String, pkg: String) = kotlinx.coroutines.flow.emptyFlow<io.yamsergey.dta.protocol.network.ScriptsChanged>()
    override fun layoutSelections(serial: String, pkg: String) = selections.flow(serial, pkg)
    override fun archiveDelete(target: io.yamsergey.dta.daemon.store.DeleteTarget, confirm: Boolean) =
        io.yamsergey.dta.protocol.network.ArchiveDeletion(confirm, io.yamsergey.dta.protocol.network.ArchiveDeleted(0, 0, 0, 0))
}

