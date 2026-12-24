package io.yamsergey.dta.mcp

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.daemon.server.FakeOperations
import io.yamsergey.dta.daemon.server.FakeSidekick
import io.yamsergey.dta.daemon.server.OperationDispatcher
import io.yamsergey.dta.daemon.server.Selector
import io.yamsergey.dta.protocol.data.*
import io.yamsergey.dta.protocol.layout.*
import io.yamsergey.dta.protocol.network.*
import io.yamsergey.dta.protocol.ops.Catalog
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.timeline.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.extension.ExtendWith
import java.io.File
import java.nio.file.Files
import java.util.Base64

/** The fixtures of the bound tests: every operation an agent is offered, with data ten times the bound (shared by the CLI's text guard). */
open class BoundFixtures {
    val bound = ResultBound.DEFAULT_MAX_BYTES
    val tenTimes = bound * 10

    /** The smallest fixture whose encoding is at least ten times the bound. */
    fun <T> big(serializer: KSerializer<T>, make: (Int) -> T): T {
        var n = 32
        while (true) {
            val value = make(n)
            if (DtaJson.encodeToString(serializer, value).toByteArray().size >= tenTimes) return value
            n *= 2
        }
    }

    fun text(n: Int, prefix: String) = prefix + "x".repeat(n)

    // ---- fixtures, by the model each operation answers ----

    val tree = big(LayoutCapture.serializer()) { n ->
        val cols = 25
        LayoutCapture(
            Screen(1080, 2400, 2.6f, "MainActivity"), CaptureSource.SIDEKICK,
            listOf(
                Window(
                    type = WindowType.APPLICATION, zOrder = 0,
                    root = ViewNode(
                        1, Rect(0, 0, 1080, 2400), "android.widget.FrameLayout", resourceId = "android:id/content",
                        children = (0 until n / cols + 1).map { r ->
                            ViewNode(
                                1000L + r * 100, Rect(0, r, 1080, r + 40), "androidx.recyclerview.widget.RecyclerView", resourceId = "app:id/row$r",
                                children = (0 until cols).map { c ->
                                    ViewNode(1000L + r * 100 + c + 1, Rect(c, r, c + 40, r + 40), "android.widget.TextView", text = "Row $r cell $c", resourceId = "app:id/cell")
                                },
                            )
                        },
                    ),
                ),
            ),
        )
    }

    val treeMatches = tree.windows.flatMap { w -> w.root.walk().filter { it.id != null && it.id!! % 100 != 0L && it.id!! > 1000 }.map { Match(0, it.withChildren(emptyList())) }.toList() }

    val bigEntries = (1..4000).map { i ->
        HttpEntry(
            "r1-1:$i", "r1-1", 1_700_000_000_000 + i, "okhttp3", method = "GET", url = "https://api.example.com/v1/catalog/items/$i?page=$i&sort=name&filter=${"abc".repeat(10)}",
            state = HttpState.COMPLETE, status = 200, durationMs = 142, protocol = "h2",
            requestHeaders = listOf(Header("accept", "application/json"), Header("user-agent", "agent/1.0")),
            responseBody = BodyInfo(BodyPart.RESPONSE, 18_841, completeness = Completeness.COMPLETE),
        )
    }

    /** One entry whose response headers alone are ten times the bound (a header is one value of 1000 characters). */
    val fatEntry = HttpEntry(
        "r1-1:1", "r1-1", 1_700_000_000_000, "okhttp3", method = "GET", url = "https://api.example.com/fat", state = HttpState.COMPLETE, status = 200,
        requestHeaders = listOf(Header("accept", "*/*")),
        responseHeaders = (1..700).map { Header("x-fat-$it", "v".repeat(1000)) },
    )

    /** One entry with a single response header of 1 MB (D-268: a value is windowed inside its item). */
    val megaHeader = "m".repeat(1_000_000)
    val megaEntry = fatEntry.copy(id = "r1-1:2", responseHeaders = listOf(Header("x-small", "1"), Header("x-mega", megaHeader), Header("x-after", "2")))

    val bigEvents = (1..3000).map { i ->
        TimelineEvent("e:$i", i.toLong(), i * 10L, 1_700_000_000_000 + i, "ui", "ui/toast", title = "Toast number $i with a long text that says what happened on the screen")
    }

    /** One event whose title alone is 200 KB, between two small ones (D-280: a value is windowed inside its item). */
    val bigTitle = "w".repeat(200_000)
    val bigEvent = TimelineEvent("e:big", 2, 20L, 1_700_000_000_002, "dta", "data/write", title = bigTitle)
    val bigEventKinds = buildJsonObject { put("kinds", JsonArray(listOf(JsonPrimitive("data/write")))) }

    val steps = (1..4000).map { i ->
        SequenceStep(1_700_000_000_000 + i, "app", "server", "GET /v1/catalog/items/$i", eventId = "e:$i", entryId = "r1-1:$i", detail = "request $i " + "detail ".repeat(8))
    }

    val graph = big(StateGraph.serializer()) { n ->
        StateGraph(
            listOf("nav.destination", "app.cart"),
            nodes = (1..n).map { StateNode(StateRef("s$it", mapOf("nav.destination" to "screen$it", "app.cart" to "$it items"), "screen$it with $it items"), 1, 100L) },
            transitions = (1..n).map { Transition("s$it", "s${it + 1}", 1, listOf("e:$it", "e:${it + 1}")) },
            window = GraphWindow(0, 1000),
        )
    }

    val path = big(StatePath.serializer()) { n ->
        StatePath("s1", "s$n", (1..n).map { Transition("s$it", "s${it + 1}", 1, listOf("e:$it")) }, true)
    }

    val chain = big(CauseChain.serializer()) { n ->
        val nodes = (1..n).map { TimelineEvent("e:$it", it.toLong(), it * 10L, it * 10L, "ui", "ui/toast", title = "event $it") }
        CauseChain(nodes.first(), ChainDirection.EFFECTS, nodes, (2..n).map { ChainLink("e:1", "e:$it", CauseLink("e:1", Basis.EXACT, "issued-during:click")) })
    }

    val scriptLines = big(ScriptLogPage.serializer()) { n ->
        ScriptLogPage((1..n).map { ScriptLogLine(it.toLong(), 1_700_000_000_000 + it, ScriptLogLevel.LOG, message = "handler saw entry $it with a message that is a little long") }, next = n.toLong() + 1)
    }

    val queryRows = big(QueryPage.serializer()) { n ->
        QueryPage("db:app.db", listOf("id", "name", "notes"), (1..n).map { listOf(Cell(CellType.INTEGER, "$it"), Cell(CellType.TEXT, "name $it"), Cell(CellType.TEXT, text(400, "note $it "))) }, 0, total = n)
    }

    val prefs = big(PrefsContent.serializer()) { n ->
        PrefsContent("prefs:settings", (1..n).map { PrefEntry("key_$it", PrefType.STRING, JsonPrimitive("value number $it")) }, Access.LIVE, "n")
    }

    /** A message of 30000 text fields, each a number of its own: decoded by number it is far over the bound. */
    val protoBytes: ByteArray = java.io.ByteArrayOutputStream().also { out ->
        fun varint(v: Int) { var x = v; while (x >= 0x80) { out.write((x and 0x7f) or 0x80); x = x ushr 7 }; out.write(x) }
        for (i in 1..30_000) { val t = "decoded text $i".toByteArray(); varint((i shl 3) or 2); varint(t.size); out.write(t) }
    }.toByteArray()

    val files = big(FileListing.serializer()) { n ->
        FileListing("data:/files", (1..n).map { FileEntry("file_$it.json", "data:/files/file_$it.json", false, 1000L + it, 1_700_000_000_000) }, 0, n)
    }

    val threads = big(ThreadList.serializer()) { n ->
        ThreadList((1..n).map { ThreadInfo(it.toLong(), "worker-$it", "RUNNABLE", true, 5, "main", (1..20).map { f -> "app.pkg.Class$f.method$f(Class$f.kt:$f)" }) })
    }

    val di = big(DiReport.serializer()) { n ->
        DiReport(listOf(
            DiGraph("hilt", "SingletonComponent", (1..n).map { DiBinding("app.data.Repository$it", "repository$it", "app.data.RepositoryImpl$it", true, "singleton", id = "SingletonComponent.$it", dependsOn = listOf("SingletonComponent.${it + 1}")) }, note = "note"),
        ))
    }

    val functions = big(FunctionList.serializer()) { n -> FunctionList((1..n).map { AppFunctionInfo("fn$it", "dta-state", "A function that does number $it " + "long ".repeat(8), true) }) }

    val activities = big(RuntimeActivities.serializer()) { n ->
        RuntimeActivities(1, "app", (1..n).map { ActivityInfo(id = "a$it", className = "app.Activity$it", state = "resumed", task = 1, intent = "android.intent.action.VIEW app://open/$it ".repeat(2)) })
    }

    val navigation = big(NavigationState.serializer()) { n ->
        NavigationState((1..n).map { h ->
            NavHostInfo(
                "c$h", "navigation", listOf(NavEntryInfo(route = "route/$h", arguments = mapOf("id" to "$h"), lifecycle = "resumed")),
                NavDestinationInfo(route = "root$h", navigator = "navigation", children = (1..12).map { NavDestinationInfo(route = "route$h/$it/{arg}", id = it, label = "Destination $it", navigator = "composable", arguments = listOf("arg"), deepLinks = listOf("app://open/$h/$it/{arg}")) }),
            )
        })
    }

    val schemaDb = big(DbSchema.serializer()) { n ->
        DbSchema("db:app.db", (1..n).map { DbObject("table_$it", "table", columns = (1..10).map { c -> DbColumn("column_$c", "TEXT") }) }, access = Access.LIVE, accessNote = "n")
    }

    val storeList = big(StoreList.serializer()) { n ->
        StoreList((1..n).map { StoreInfo("db:store_$it.db", StoreKind.DATABASE, "store_$it.db", "/data/data/app/databases/store_$it.db", 100L, "room", Access.LIVE, "note") })
    }

    val archiveListing = ArchiveListing(emptyList(), 0)

    /** The service behind the dispatcher, answering the way the real ones page: by the call's own limit. */
    inner class BigOperations : FakeOperations() {
        override suspend fun layout(serial: String, pkg: String?, filters: LayoutFilter?, detail: DetailLevel, frameworkFrames: Boolean, screen: io.yamsergey.dta.daemon.layout.ScreenRequest?): LayoutCapture {
            if (filters == null) return tree
            return tree.copy(windows = emptyList(), filtersApplied = true, matches = treeMatches)
        }
        override suspend fun networkEntry(serial: String, pkg: String, id: String, redact: Boolean) = NetworkEntryDetail(if (id == "r1-1:2") megaEntry else fatEntry)
        private fun startAfter(before: String?) = before?.let { id -> bigEntries.indexOfFirst { it.id == id } + 1 } ?: 0
        override suspend fun network(serial: String, pkg: String, query: NetworkQuery): NetworkPage {
            val start = startAfter(query.before)
            val page = bigEntries.drop(start).take(query.limit)
            return NetworkPage(page, next = if (start + page.size < bigEntries.size) page.last().id else null, coverage = Coverage(searched = bigEntries.size, stored = bigEntries.size, persisted = true))
        }
        override suspend fun networkSearch(serial: String, pkg: String, query: NetworkQuery): SearchPage {
            val start = startAfter(query.before)
            val page = bigEntries.drop(start).take(query.limit)
            return SearchPage(
                page.map { EntryHits(it.id, it.timeMs, listOf(SearchHit(it.id, SearchPlace.RESPONSE_BODY, "match", 0, 5, Fuzzy.Excerpt("excerpt of entry ${it.id} " + "match ".repeat(10), 0, 5)))) },
                next = if (start + page.size < bigEntries.size) page.last().id else null,
            )
        }
        override suspend fun networkScriptLogs(serial: String, pkg: String, since: Long, id: String?) = ScriptLogPage(scriptLines.lines.filter { it.seq >= since }, scriptLines.next)
        override suspend fun timelineEvents(serial: String, pkg: String, since: String?, sinceMs: Long?, sources: Set<String>, kinds: Set<String>, limit: Int, ignoreSavedFilters: Boolean, spans: Boolean) =
            if ("data/write" in kinds || limit == Int.MAX_VALUE) TimelinePage(listOf(bigEvents[0], bigEvent, bigEvents[1]), next = "s:3")
            else TimelinePage(bigEvents.take(limit), next = "s:$limit", more = bigEvents.size > limit)
        override suspend fun timelineSequence(serial: String, pkg: String, limit: Int, q: String?, sinceMs: Long?, flow: String?, ignoreSavedFilters: Boolean, redact: Boolean, kinds: Set<String>, spans: Boolean) =
            SequencePage(steps.takeLast(limit), steps.size, listOf(SequenceLane("app", "App"), SequenceLane("server", "Server")))
        override suspend fun timelineCauses(serial: String, pkg: String, event: String, direction: ChainDirection, depth: Int, inferred: Boolean, ignoreSavedFilters: Boolean) =
            if (event == "e:big") CauseChain(bigEvent, ChainDirection.EFFECTS, listOf(bigEvent), emptyList()) else chain
        override suspend fun stateGraph(serial: String, pkg: String, facets: List<String>?, minHoldMs: Long, inferred: Boolean) = graph
        override suspend fun statePath(serial: String, pkg: String, from: String, to: String?, facets: List<String>?) = path
    }

    fun json(s: String): JsonElement = DtaJson.parseToJsonElement(s)
    fun <T> enc(s: KSerializer<T>, v: T): JsonElement = DtaJson.encodeToJsonElement(s, v)

    val sidekick = FakeSidekick { method, p ->
        val limit = (p["limit"] as? JsonPrimitive)?.content?.toIntOrNull()
        when (method) {
            "data_list" -> enc(StoreList.serializer(), storeList)
            "data_db_schema" -> enc(DbSchema.serializer(), schemaDb)
            "data_db_query" -> {
                val offset = (p["offset"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
                val take = limit ?: 100
                enc(QueryPage.serializer(), queryRows.copy(rows = queryRows.rows.drop(offset).take(take), offset = offset))
            }
            "data_prefs_read" -> enc(PrefsContent.serializer(), prefs)
            "data_proto_read" -> {
                buildJsonObject { put("store", "datastore:profile.pb"); put("base64", Base64.getEncoder().encodeToString(protoBytes)); put("sizeBytes", protoBytes.size); put("access", "file"); put("accessNote", "n") }
            }
            "data_files_list" -> enc(FileListing.serializer(), files)
            "data_files_read" -> {
                val bytes = text(tenTimes, "line of a long text file\n").toByteArray()
                buildJsonObject { put("path", p["path"]!!.jsonPrimitive.content); put("offset", 0); put("base64", Base64.getEncoder().encodeToString(bytes)); put("sizeBytes", bytes.size.toLong()) }
            }
            "runtime_viewmodels" -> json("""{"viewModels":[${(1..400).joinToString(",") { i -> """{"id":"v$i","className":"app.Vm$i","key":"vm-$i","owner":"activity Main","properties":[${(1..12).joinToString(",") { j -> """{"path":"p$j","name":"p$j","kind":"field","type":"String","value":"${"x".repeat(150)}","short":"${"x".repeat(30)}","editable":false}""" }}]}""" }}]}""")
            "runtime_heap_fields" -> json("""{"fields":{"instance":4294967297,"className":"app.Wide","fields":[${(1..2000).joinToString(",") { i -> """{"name":"f$i","declaredIn":"app.Wide","type":"java.lang.String","value":"${"y".repeat(60)}","length":60}""" }}]}}""")
            "runtime_viewmodel" -> if (p["part"]?.jsonPrimitive?.content == "v2") json("""{"part":"v2","name":"state","type":"State","kind":"field","short":"text","total":1000000,"offset":0,"value":"${"s".repeat(1_000_000)}","children":[{"path":"big","name":"big","kind":"field","type":"String","value":"${"f".repeat(1_000_000)}","editable":false,"part":"v2/big"},{"path":"small","name":"small","kind":"field","type":"String","value":"ok","editable":false}]}""") else json("""{"part":"v1","name":"state","type":"State","kind":"stateflow","short":"State","total":3000,"offset":0,"omitted":[{"kind":"items","count":2950,"next":"50"}],"how":"next page: part=v1 offset=50 limit=50","value":{"items":[${(1..3000).joinToString(",") { i -> "\"item number $i " + "z".repeat(20) + "\"" }}]},"children":[${(1..3000).joinToString(",") { i -> """{"path":"c$i","name":"c$i","kind":"field","type":"String","value":"${"y".repeat(150)}","short":"${"y".repeat(30)}","editable":false}""" }}]}""")
            "runtime_threads" -> enc(ThreadList.serializer(), threads)
            "runtime_di" -> enc(DiReport.serializer(), di)
            "runtime_functions" -> enc(FunctionList.serializer(), functions)
            "runtime_activities" -> enc(RuntimeActivities.serializer(), activities)
            "runtime_navigation" -> enc(NavigationState.serializer(), navigation)
            else -> error("no fixture for $method")
        }
    }

    val dir = Files.createTempDirectory("catalog-bound").toFile()
    val fake = BigOperations().also { it.sidekick = sidekick }
    /** The agents' masking on (the default) and off: with it off the values are as the app holds them. */
    fun dispatcherWith(masking: Boolean) = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(masking))
    fun toolsWith(masking: Boolean): McpTools {
        val dispatcher = dispatcherWith(masking)
        return McpTools(call = { op, params -> dispatcher.dispatch(op, params, ClientKind.MCP) })
    }
    val settings = listOf(true to "masked", false to "values as they are")

    /** One case: [op] asked as an agent asks it, and whether its answer leaves items out (so it must say how to read them). */
    class Case(val op: String, val params: JsonObject = JsonObject(emptyMap()), val leavesOut: Boolean = true, val label: String = op, val maskedFits: Boolean = false)

    fun params(vararg p: Pair<String, Any>) = buildJsonObject { p.forEach { (k, v) -> when (v) { is Boolean -> put(k, v); is Number -> put(k, v); else -> put(k, v.toString()) } } }

    val cases = listOf(
        Case("layout.tree"),
        Case("layout.tree", params("type" to "TextView"), label = "layout.tree with a filter of many matches"),
        Case("network.entry", params("id" to "r1-1:1")),
        Case("runtime.viewmodel", params("part" to "v1")),
        Case("network.entry", params("id" to "r1-1:2"), label = "network.entry with one 1 MB header"),
        Case("runtime.viewmodel", params("part" to "v2"), label = "runtime.viewmodel with a 1 MB string value and a 1 MB string field", maskedFits = true),
        Case("network.list"),
        Case("network.list", params("limit" to 1000), label = "network.list limit=1000"),
        Case("network.search", params("q" to "match")),
        Case("links.list"),
        Case("network.script.logs"),
        Case("timeline.events"),
        Case("timeline.events", params("limit" to 500), label = "timeline.events limit=500"),
        Case("timeline.sequence"),
        Case("timeline.events", bigEventKinds, label = "timeline.events with one 200 KB event"),
        Case("timeline.causes", params("event" to "e:big", "depth" to 1), label = "timeline.causes of one 200 KB event"),
        Case("timeline.sequence", params("limit" to 2000), label = "timeline.sequence limit=2000"),
        Case("timeline.causes", params("event" to "e:1")),
        Case("state.graph"),
        Case("state.path", params("from" to "s1")),
        Case("data.list"),
        Case("data.db.schema", params("store" to "db:app.db")),
        Case("data.db.query", params("store" to "db:app.db", "sql" to "SELECT * FROM notes")),
        Case("data.db.query", params("store" to "db:app.db", "sql" to "SELECT * FROM notes", "limit" to 1000), label = "data.db.query limit=1000"),
        Case("data.prefs.read", params("store" to "prefs:settings")),
        Case("data.proto.read", params("store" to "datastore:profile.pb")),
        Case("data.files.list", params("path" to "data:/files")),
        Case("data.files.read", params("path" to "data:/files/big.txt")),
        Case("runtime.threads"),
        Case("runtime.viewmodels"),
        Case("runtime.heap.fields", params("instance" to 4294967297L, "values" to true)),
        Case("runtime.di"),
        Case("runtime.functions"),
        Case("runtime.activities"),
        Case("runtime.navigation"),
    )

    /** Operations an agent is offered whose answers are small by what they are: a status, one record, a count or a write's result. */
    val smallByNature = mapOf(
        "devices.list" to "one line per connected device", "apps.list" to "one line per app with DTA inside", "capability.report" to "a fixed report",
        "layout.selection" to "the developer's selection", "layout.select" to "the selection it set",
        "network.body" to "a body too large goes to a file (McpTools)",
        "network.clear" to "a count", "network.history" to "a summary", "network.history.set" to "a summary",
        "network.export" to "writes the file it is told", "network.script.set" to "one script", "network.script.clear" to "a count", "network.script.status" to "one script", "network.script.list" to "the app's own scripts, without sources", "network.script.enable" to "one script", "network.script.remove" to "a flag",
        "network.ws.push" to "a result", "network.schema.add" to "one set", "network.schema.sync" to "a result", "network.schema.list" to "the app's own schema sets",
        "network.schema.remove" to "a result", "network.mapping.add" to "one mapping", "network.mapping.list" to "the app's own mappings", "network.mapping.remove" to "a flag",
        "network.format.add" to "one rule", "network.format.test" to "a bounded sample", "network.format.list" to "the app's own rules", "network.format.remove" to "a flag",
        "network.filters.list" to "the saved filters", "network.filters.add" to "the saved filters", "network.filters.remove" to "the saved filters",
        "links.entry" to "one link", "links.open" to "a result", "links.verification" to "a state",
        "timeline.hidden" to "ids the saved filters hide, read by a view", "timeline.flow.start" to "one flow", "timeline.flow.end" to "one flow",
        "timeline.flow.list" to "the named flows", "timeline.flow.rename" to "one flow", "timeline.flow.remove" to "a flag", "timeline.enabled" to "a switch",
        "web.capture" to "a switch", "web.status" to "a status", "web.reload" to "a flag", "web.devtools" to "a status", "state.current" to "one facet per source",
        "data.db.exec" to "a count", "data.prefs.set" to "a write's result", "data.prefs.remove" to "a write's result", "data.proto.write" to "a write's result",
        "data.files.write" to "a write's result", "data.files.mkdir" to "a write's result", "data.files.delete" to "a write's result",
        "runtime.navigate" to "a write's result", "runtime.back" to "a write's result", "runtime.vm.set" to "a write's result", "runtime.saved.set" to "a write's result",
        "runtime.memory" to "fixed numbers", "runtime.invoke" to "a function's own result", "runtime.heap.snapshot" to "a summary", "runtime.heap.snapshots" to "at most 20 snapshots",
        "runtime.heap.compare" to "top rows (default 100), cut by test McpHeapCompareBoundTest", "runtime.heap.instances" to "a page (limit), with file and fields (E1)",
                "archive.list" to "one row per kept epoch", "archive.delete" to "a count",
        "daemon.status" to "a status", "network.storage" to "a status", "agents.redaction" to "a flag",
    )
}
