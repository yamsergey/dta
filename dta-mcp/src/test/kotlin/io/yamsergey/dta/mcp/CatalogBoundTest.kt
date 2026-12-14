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
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.extension.ExtendWith
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 077 G1 (SC-001, R12): every operation an agent is offered, through the dispatcher (FakeOperations, FakeSidekick) and the real
 * MCP tools and [ResultBound], over fixture data ten times the bound. With 077 the bound is a safety net: not one answer may
 * reach it, and an answer that left items out says what and how to get them (`omitted`/`how`, a cursor, or a file).
 */
@ExtendWith(NoBoundHits::class)
class CatalogBoundTest {
    private val bound = ResultBound.DEFAULT_MAX_BYTES
    private val tenTimes = bound * 10

    /** The smallest fixture whose encoding is at least ten times the bound. */
    private fun <T> big(serializer: KSerializer<T>, make: (Int) -> T): T {
        var n = 32
        while (true) {
            val value = make(n)
            if (DtaJson.encodeToString(serializer, value).toByteArray().size >= tenTimes) return value
            n *= 2
        }
    }

    private fun text(n: Int, prefix: String) = prefix + "x".repeat(n)

    // ---- fixtures, by the model each operation answers ----

    private val tree = big(LayoutCapture.serializer()) { n ->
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

    private val treeMatches = tree.windows.flatMap { w -> w.root.walk().filter { it.id != null && it.id!! % 100 != 0L && it.id!! > 1000 }.map { Match(0, it.withChildren(emptyList())) }.toList() }

    private val bigEntries = (1..4000).map { i ->
        HttpEntry(
            "r1-1:$i", "r1-1", 1_700_000_000_000 + i, "okhttp3", method = "GET", url = "https://api.example.com/v1/catalog/items/$i?page=$i&sort=name&filter=${"abc".repeat(10)}",
            state = HttpState.COMPLETE, status = 200, durationMs = 142, protocol = "h2",
            requestHeaders = listOf(Header("accept", "application/json"), Header("user-agent", "agent/1.0")),
            responseBody = BodyInfo(BodyPart.RESPONSE, 18_841, completeness = Completeness.COMPLETE),
        )
    }

    /** One entry whose response headers alone are ten times the bound (a header is one value of 1000 characters). */
    private val fatEntry = HttpEntry(
        "r1-1:1", "r1-1", 1_700_000_000_000, "okhttp3", method = "GET", url = "https://api.example.com/fat", state = HttpState.COMPLETE, status = 200,
        requestHeaders = listOf(Header("accept", "*/*")),
        responseHeaders = (1..700).map { Header("x-fat-$it", "v".repeat(1000)) },
    )

    /** One entry with a single response header of 1 MB (D-268: a value is windowed inside its item). */
    private val megaHeader = "m".repeat(1_000_000)
    private val megaEntry = fatEntry.copy(id = "r1-1:2", responseHeaders = listOf(Header("x-small", "1"), Header("x-mega", megaHeader), Header("x-after", "2")))

    private val bigEvents = (1..3000).map { i ->
        TimelineEvent("e:$i", i.toLong(), i * 10L, 1_700_000_000_000 + i, "ui", "ui/toast", title = "Toast number $i with a long text that says what happened on the screen")
    }

    /** One event whose title alone is 200 KB, between two small ones (D-280: a value is windowed inside its item). */
    private val bigTitle = "w".repeat(200_000)
    private val bigEvent = TimelineEvent("e:big", 2, 20L, 1_700_000_000_002, "dta", "data/write", title = bigTitle)
    private val bigEventKinds = buildJsonObject { put("kinds", JsonArray(listOf(JsonPrimitive("data/write")))) }

    private val steps = (1..4000).map { i ->
        SequenceStep(1_700_000_000_000 + i, "app", "server", "GET /v1/catalog/items/$i", eventId = "e:$i", entryId = "r1-1:$i", detail = "request $i " + "detail ".repeat(8))
    }

    private val graph = big(StateGraph.serializer()) { n ->
        StateGraph(
            listOf("nav.destination", "app.cart"),
            nodes = (1..n).map { StateNode(StateRef("s$it", mapOf("nav.destination" to "screen$it", "app.cart" to "$it items"), "screen$it with $it items"), 1, 100L) },
            transitions = (1..n).map { Transition("s$it", "s${it + 1}", 1, listOf("e:$it", "e:${it + 1}")) },
            window = GraphWindow(0, 1000),
        )
    }

    private val path = big(StatePath.serializer()) { n ->
        StatePath("s1", "s$n", (1..n).map { Transition("s$it", "s${it + 1}", 1, listOf("e:$it")) }, true)
    }

    private val chain = big(CauseChain.serializer()) { n ->
        val nodes = (1..n).map { TimelineEvent("e:$it", it.toLong(), it * 10L, it * 10L, "ui", "ui/toast", title = "event $it") }
        CauseChain(nodes.first(), ChainDirection.EFFECTS, nodes, (2..n).map { ChainLink("e:1", "e:$it", CauseLink("e:1", Basis.EXACT, "issued-during:click")) })
    }

    private val scriptLines = big(ScriptLogPage.serializer()) { n ->
        ScriptLogPage((1..n).map { ScriptLogLine(it.toLong(), 1_700_000_000_000 + it, ScriptLogLevel.LOG, message = "handler saw entry $it with a message that is a little long") }, next = n.toLong() + 1)
    }

    private val queryRows = big(QueryPage.serializer()) { n ->
        QueryPage("db:app.db", listOf("id", "name", "notes"), (1..n).map { listOf(Cell(CellType.INTEGER, "$it"), Cell(CellType.TEXT, "name $it"), Cell(CellType.TEXT, text(400, "note $it "))) }, 0, total = n)
    }

    private val prefs = big(PrefsContent.serializer()) { n ->
        PrefsContent("prefs:settings", (1..n).map { PrefEntry("key_$it", PrefType.STRING, JsonPrimitive("value number $it")) }, Access.LIVE, "n")
    }

    /** A message of 30000 text fields, each a number of its own: decoded by number it is far over the bound. */
    private val protoBytes: ByteArray = java.io.ByteArrayOutputStream().also { out ->
        fun varint(v: Int) { var x = v; while (x >= 0x80) { out.write((x and 0x7f) or 0x80); x = x ushr 7 }; out.write(x) }
        for (i in 1..30_000) { val t = "decoded text $i".toByteArray(); varint((i shl 3) or 2); varint(t.size); out.write(t) }
    }.toByteArray()

    private val files = big(FileListing.serializer()) { n ->
        FileListing("data:/files", (1..n).map { FileEntry("file_$it.json", "data:/files/file_$it.json", false, 1000L + it, 1_700_000_000_000) }, 0, n)
    }

    private val threads = big(ThreadList.serializer()) { n ->
        ThreadList((1..n).map { ThreadInfo(it.toLong(), "worker-$it", "RUNNABLE", true, 5, "main", (1..20).map { f -> "app.pkg.Class$f.method$f(Class$f.kt:$f)" }) })
    }

    private val di = big(DiReport.serializer()) { n ->
        DiReport(listOf(
            DiGraph("hilt", "SingletonComponent", (1..n).map { DiBinding("app.data.Repository$it", "repository$it", "app.data.RepositoryImpl$it", true, "singleton", id = "SingletonComponent.$it", dependsOn = listOf("SingletonComponent.${it + 1}")) }, note = "note"),
        ))
    }

    private val functions = big(FunctionList.serializer()) { n -> FunctionList((1..n).map { AppFunctionInfo("fn$it", "dta-state", "A function that does number $it " + "long ".repeat(8), true) }) }

    private val activities = big(RuntimeActivities.serializer()) { n ->
        RuntimeActivities(1, "app", (1..n).map { ActivityInfo(id = "a$it", className = "app.Activity$it", state = "resumed", task = 1, intent = "android.intent.action.VIEW app://open/$it ".repeat(2)) })
    }

    private val navigation = big(NavigationState.serializer()) { n ->
        NavigationState((1..n).map { h ->
            NavHostInfo(
                "c$h", "navigation", listOf(NavEntryInfo(route = "route/$h", arguments = mapOf("id" to "$h"), lifecycle = "resumed")),
                NavDestinationInfo(route = "root$h", navigator = "navigation", children = (1..12).map { NavDestinationInfo(route = "route$h/$it/{arg}", id = it, label = "Destination $it", navigator = "composable", arguments = listOf("arg"), deepLinks = listOf("app://open/$h/$it/{arg}")) }),
            )
        })
    }

    private val schemaDb = big(DbSchema.serializer()) { n ->
        DbSchema("db:app.db", (1..n).map { DbObject("table_$it", "table", columns = (1..10).map { c -> DbColumn("column_$c", "TEXT") }) }, access = Access.LIVE, accessNote = "n")
    }

    private val storeList = big(StoreList.serializer()) { n ->
        StoreList((1..n).map { StoreInfo("db:store_$it.db", StoreKind.DATABASE, "store_$it.db", "/data/data/app/databases/store_$it.db", 100L, "room", Access.LIVE, "note") })
    }

    private val archiveListing = ArchiveListing(emptyList(), 0)

    /** The service behind the dispatcher, answering the way the real ones page: by the call's own limit. */
    private inner class BigOperations : FakeOperations() {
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
        override suspend fun networkScriptLogs(serial: String, pkg: String, since: Long) = ScriptLogPage(scriptLines.lines.filter { it.seq >= since }, scriptLines.next)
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

    private fun json(s: String): JsonElement = DtaJson.parseToJsonElement(s)
    private fun <T> enc(s: KSerializer<T>, v: T): JsonElement = DtaJson.encodeToJsonElement(s, v)

    private val sidekick = FakeSidekick { method, p ->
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
            "runtime_viewmodel" -> if (p["part"]?.jsonPrimitive?.content == "v2") json("""{"part":"v2","name":"state","type":"State","kind":"field","short":"text","total":1000000,"offset":0,"value":"${"s".repeat(1_000_000)}","children":[{"path":"big","name":"big","kind":"field","type":"String","value":"${"f".repeat(1_000_000)}","editable":false,"part":"v2/big"},{"path":"small","name":"small","kind":"field","type":"String","value":"ok","editable":false}]}""") else json("""{"part":"v1","name":"state","type":"State","kind":"stateflow","short":"State","total":3000,"offset":0,"value":{"items":[${(1..3000).joinToString(",") { i -> "\"item number $i " + "z".repeat(20) + "\"" }}]},"children":[${(1..3000).joinToString(",") { i -> """{"path":"c$i","name":"c$i","kind":"field","type":"String","value":"${"y".repeat(150)}","short":"${"y".repeat(30)}","editable":false}""" }}]}""")
            "runtime_threads" -> enc(ThreadList.serializer(), threads)
            "runtime_di" -> enc(DiReport.serializer(), di)
            "runtime_functions" -> enc(FunctionList.serializer(), functions)
            "runtime_activities" -> enc(RuntimeActivities.serializer(), activities)
            "runtime_navigation" -> enc(NavigationState.serializer(), navigation)
            else -> error("no fixture for $method")
        }
    }

    private val dir = Files.createTempDirectory("catalog-bound").toFile()
    private val fake = BigOperations().also { it.sidekick = sidekick }
    /** The agents' masking on (the default) and off: with it off the values are as the app holds them. */
    private fun toolsWith(masking: Boolean): McpTools {
        val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(masking))
        return McpTools(call = { op, params -> dispatcher.dispatch(op, params, ClientKind.MCP) })
    }
    private val settings = listOf(true to "masked", false to "values as they are")

    /** One case: [op] asked as an agent asks it, and whether its answer leaves items out (so it must say how to read them). */
    private class Case(val op: String, val params: JsonObject = JsonObject(emptyMap()), val leavesOut: Boolean = true, val label: String = op, val maskedFits: Boolean = false)

    private fun params(vararg p: Pair<String, Any>) = buildJsonObject { p.forEach { (k, v) -> when (v) { is Boolean -> put(k, v); is Number -> put(k, v); else -> put(k, v.toString()) } } }

    private val cases = listOf(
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
    private val smallByNature = mapOf(
        "devices.list" to "one line per connected device", "apps.list" to "one line per app with DTA inside", "capability.report" to "a fixed report",
        "layout.selection" to "the developer's selection", "layout.select" to "the selection it set",
        "network.body" to "a body too large goes to a file (McpTools)",
        "network.clear" to "a count", "network.history" to "a summary", "network.history.set" to "a summary",
        "network.export" to "writes the file it is told", "network.script.set" to "a status", "network.script.clear" to "a flag", "network.script.status" to "a status",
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

    @Test
    fun `every operation an agent is offered is driven here or small by what it is`() {
        val driven = cases.map { it.op }.toSet()
        val named = Catalog.agentTools.map { it.name }.toSet()
        assertEquals(emptyList(), named.filter { it !in driven && it !in smallByNature }, "operations with neither a ten-times case nor a reason")
        assertEquals(emptyList(), (driven + smallByNature.keys).filter { it !in named }, "cases for operations that are not offered to agents")
        assertEquals(emptyList(), driven.filter { it in smallByNature }, "both driven and called small")
    }

    @TestFactory
    fun `no answer reaches the bound and each says what it left out`(): List<DynamicTest> = settings.flatMap { (masking, setting) -> cases.map { case ->
        DynamicTest.dynamicTest("${case.label} ($setting)") {
            val tools = toolsWith(masking)
            val before = BoundHits.shared.records().size
            val spec = Catalog.agentTools.first { it.name == case.op }
            val out = runBlocking { tools.invoke(spec.toolName, case.params) }
            assertFalse(out.isError, "${case.label}: ${out.text}")
            val hits = BoundHits.shared.records().drop(before).filter { it.op == case.op }
            assertEquals(emptyList(), hits, "${case.label}: the bound cut or replaced the answer")
            assertTrue(out.text.toByteArray().size <= bound, "${case.label}: ${out.text.length} bytes")
            val answer = DtaJson.parseToJsonElement(out.text.substringBefore("\n\n"))
            assertEquals(emptyList(), internalNames(answer), "${case.label}: a note or how names an internal parameter")
            assertFalse(out.text.contains("\"tooLarge\""), "${case.label}: tooLarge")
            if (case.leavesOut && !(masking && (case.op in maskedWhole || case.maskedFits))) assertEquals(emptyList(), statementMisses(answer, case.op), "${case.label}: left items out without a concrete statement")
        }
    } }

    /**
     * D-237: the bound is a net, for the detailed form too. Every case whose operation has a `form` is asked detailed as an agent can ask
     * it: the answer is within the bound, never cut or tooLarge, and says what it left out.
     */
    @TestFactory
    fun `a detailed answer to an agent is fitted, never the bound's cut`(): List<DynamicTest> = settings.flatMap { (masking, setting) ->
        cases.filter { c -> Catalog.agentTools.first { it.name == c.op }.param("form") != null }.map { case ->
            DynamicTest.dynamicTest("${case.label} detailed ($setting)") {
                val tools = toolsWith(masking)
                val before = BoundHits.shared.records().size
                val spec = Catalog.agentTools.first { it.name == case.op }
                val out = runBlocking { tools.invoke(spec.toolName, JsonObject(case.params + ("form" to JsonPrimitive("detailed")))) }
                assertFalse(out.isError, "${case.label}: ${out.text}")
                assertEquals(emptyList(), BoundHits.shared.records().drop(before).filter { it.op == case.op }, "${case.label}: the bound cut or replaced the answer")
                assertFalse(out.text.contains("\"tooLarge\""), "${case.label}: tooLarge")
                assertTrue(out.text.toByteArray().size <= bound, "${case.label}: ${out.text.length} bytes")
                val answer = DtaJson.parseToJsonElement(out.text.substringBefore("\n\n"))
                assertEquals(emptyList(), internalNames(answer), "${case.label}: a note or how names an internal parameter")
                if (case.leavesOut && case.op !in whollyFitDetailed && !(masking && (case.op in maskedWhole || case.maskedFits))) assertEquals(emptyList(), statementMisses(answer, case.op), "${case.label}: left items out without a concrete statement")
            }
        }
    }

    /** Operations whose fixture fits the bound whole in the detailed form (the concise one is cut at half of it): nothing to state. */
    private val whollyFitDetailed = setOf("timeline.sequence")

    /** Answers that are one masked value while masking is on (a text file is masked whole): nothing is left out of them. */
    private val maskedWhole = setOf("data.files.read")

    /**
     * CLIENT-060: an answer that left items out states it concretely: an object holding `omitted` (each item with a count above zero, or a
     * cursor) and a `how` that names a parameter of this very operation the caller can pass (`output=`, `since=`, `offset=`, `node=` ...),
     * not any one of omitted/how/file/next anywhere. The misses; empty is a statement that holds.
     */
    private fun statementMisses(e: JsonElement, op: String): List<String> {
        // A page that ended at its own `limit` (not cut for the budget) says where it goes on: its cursor, which the operation takes back (069: no counts).
        val holder = findHolder(e) ?: return if (op in pagedByLimit && hasCursor(e)) emptyList() else listOf("no object holds both `omitted` and `how` (answer keys: ${(e as? JsonObject)?.keys})")
        val misses = mutableListOf<String>()
        val omitted = holder["omitted"] as? JsonArray ?: return listOf("`omitted` is not a list")
        if (omitted.isEmpty()) misses += "`omitted` is empty"
        omitted.forEach { o ->
            val count = ((o as? JsonObject)?.get("count") as? JsonPrimitive)?.content?.toLongOrNull()
            val hasCursor = ((o as? JsonObject)?.get("next") as? JsonPrimitive)?.content?.let { it != "null" } == true
            if ((count == null || count <= 0) && !hasCursor) misses += "omitted item without a count above zero or a cursor: $o"
        }
        val how = (holder["how"] as? JsonPrimitive)?.content.orEmpty()
        val params = Catalog.agentTools.first { it.name == op }.params.map { it.name }.toSet() + setOf("output", "form", "fields")
        val named = Regex("""([A-Za-z]+)=""").findAll(how).map { it.groupValues[1] }.toSet()
        if (named.none { it in params }) misses += "`how` names no parameter of $op ($params) in the form name=: '$how'"
        return misses
    }

    /** D-286: the words of a `note` or a `how` never name a parameter that starts with `_` (the connection's own plumbing, `_agentSession`). */
    private fun internalNames(e: JsonElement): List<String> = when (e) {
        is JsonObject -> e.flatMap { (k, v) ->
            if ((k == "note" || k == "how") && v is JsonPrimitive && v.isString) Regex("""(^|[^A-Za-z0-9_])_[A-Za-z][A-Za-z0-9]*\s*[=:]""").findAll(v.content).map { it.value.trim() }.toList() else internalNames(v)
        }
        is JsonArray -> e.flatMap(::internalNames)
        else -> emptyList()
    }

    private val pagedByLimit = setOf("network.list", "network.search", "links.list", "timeline.events")

    private fun hasCursor(e: JsonElement): Boolean = when (e) {
        is JsonObject -> (e["next"] as? JsonPrimitive)?.let { it.content != "null" && it.content.isNotBlank() } == true || e.values.any(::hasCursor)
        is JsonArray -> e.any(::hasCursor)
        else -> false
    }

    private fun findHolder(e: JsonElement): JsonObject? = when (e) {
        is JsonObject -> if (e["omitted"] is JsonArray && (e["how"] as? JsonPrimitive)?.content?.isNotBlank() == true) e else e.values.firstNotNullOfOrNull(::findHolder)
        is JsonArray -> e.firstNotNullOfOrNull(::findHolder)
        else -> null
    }

    /**
     * D-231: an operation that advertises `output` must honour it. Each is driven here, or named with the test that does (an operation
     * that ignored `output` in the client's own path, as the streamed search did, is caught by the test named).
     */
    private val outputElsewhere = mapOf(
        "timeline.events" to "QaAgentPartsTest CLIENT-063 and PartsParityTest", "timeline.sequence" to "QaAgentPartsTest CLIENT-063",
        "runtime.viewmodels" to "PartsParityTest", "runtime.heap.instances" to "QaAgentPartsTest CLIENT-063", "runtime.heap.compare" to "McpHeapCompareBoundTest",
        "data.files.read" to "McpDataFilesTest / QaAgentPartsTest CLIENT-063 (the file's own bytes)", "network.body" to "network body tests (the body's bytes)",
        "network.export" to "its own HAR file (required output)",
    )

    /** D-268: a header value over the budget is a window of characters inside its item; `part` and `offset` read the next windows to the end. */
    @Test
    fun `a 1 MB header is read in windows by part and offset, each within the bound`() {
        val tools = toolsWith(false)
        fun call(vararg p: Pair<String, Any>): JsonObject {
            val out = runBlocking { tools.invoke("network_entry", params(*p)) }
            assertFalse(out.isError, out.text)
            assertTrue(out.text.toByteArray().size <= bound)
            return DtaJson.parseToJsonElement(out.text.substringBefore("\n\n")).jsonObject["result"]!!.jsonObject
        }
        val head = call("id" to "r1-1:2")
        val shown = head["entry"]!!.jsonObject["responseHeaders"]!!.jsonArray.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "x-mega" }
        val part = shown["part"]!!.jsonPrimitive.content
        assertEquals(1_000_000, shown["total"]!!.jsonPrimitive.content.toInt())
        val read = StringBuilder(shown["value"]!!.jsonPrimitive.content)
        assertTrue(read.length in 1 until 1_000_000)
        val item = head["omitted"]!!.jsonArray.map { it.jsonObject }.single { it["kind"]!!.jsonPrimitive.content == "value" }
        assertEquals(1_000_000 - read.length, item["count"]!!.jsonPrimitive.content.toInt())
        assertEquals(read.length.toString(), item["next"]!!.jsonPrimitive.content)
        assertTrue("offset=" in head["how"]!!.jsonPrimitive.content && "part=" in head["how"]!!.jsonPrimitive.content, head["how"].toString())
        var guard = 0
        while (read.length < 1_000_000 && guard++ < 200) {
            val w = call("id" to "r1-1:2", "part" to part, "offset" to read.length, "limit" to 16_000)
            val text = w["value"]!!.jsonPrimitive.content
            assertTrue(text.isNotEmpty())
            read.append(text)
        }
        assertEquals(megaHeader, read.toString(), "the windows read to the end are the header")
    }

    /** D-280: the 200 KB title is a window inside its event; the page keeps its other events; parts read it on to the end. */
    @Test
    fun `a 200 KB event is a window, the page keeps its other events and the title is read on by part and offset`() {
        val tools = toolsWith(false)
        fun call(tool: String, p: JsonObject): JsonObject {
            val out = runBlocking { tools.invoke(tool, p) }
            assertFalse(out.isError, out.text)
            assertTrue(out.text.toByteArray().size <= bound)
            return DtaJson.parseToJsonElement(out.text.substringBefore("\n\n")).jsonObject["result"]!!.jsonObject
        }
        val page = call("timeline_events", bigEventKinds)
        assertEquals(listOf("e:1", "e:big", "e:2"), page["events"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        val item = page["omitted"]!!.jsonArray.map { it.jsonObject }.single { it["kind"]!!.jsonPrimitive.content == "value" }
        val part = item["part"]!!.jsonPrimitive.content
        assertEquals("e:big/title", part)
        assertEquals(200_000, item["total"]!!.jsonPrimitive.content.toInt())
        val causes = call("timeline_causes", params("event" to "e:big", "depth" to 1))
        assertEquals("e:big", causes["root"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        val read = StringBuilder(page["events"]!!.jsonArray[1].jsonObject["title"]!!.jsonPrimitive.content)
        assertEquals(item["next"]!!.jsonPrimitive.content.toInt(), read.length)
        var guard = 0
        while (read.length < 200_000 && guard++ < 50) {
            val w = call("timeline_events", params("part" to part, "offset" to read.length, "limit" to 16_000))
            read.append(w["value"]!!.jsonPrimitive.content)
        }
        assertEquals(bigTitle, read.toString())
    }

    @Test
    fun `every operation that advertises output is driven with it or named with the test that does`() {
        val advertising = Catalog.agentTools.filter { it.param("output") != null }.map { it.name }.toSet()
        val driven = fileTargetCases.map { it.first }.toSet()
        assertEquals(emptyList(), advertising.filter { it !in driven && it !in outputElsewhere }, "operations offering output that nothing drives")
        assertEquals(emptyList(), (driven + outputElsewhere.keys).filter { it !in advertising }, "cases for operations that do not offer output")
    }

    private val fileTargetCases = listOf(
        Triple("data.db.query", params("store" to "db:app.db", "sql" to "SELECT * FROM notes"), queryRows.rows.size),
        Triple("network.script.logs", JsonObject(emptyMap()), scriptLines.lines.size),
        Triple("runtime.di", JsonObject(emptyMap()), di.graphs.sumOf { it.bindings.size }),
        Triple("layout.tree", JsonObject(emptyMap()), 0),
        Triple("layout.tree", params("type" to "TextView"), treeMatches.size),
        Triple("network.entry", params("id" to "r1-1:1"), fatEntry.requestHeaders!!.size + fatEntry.responseHeaders!!.size),
        Triple("runtime.viewmodel", params("part" to "v1"), 0),
        Triple("data.list", JsonObject(emptyMap()), storeList.stores.size),
        Triple("data.db.schema", params("store" to "db:app.db"), schemaDb.objects.size),
        Triple("data.prefs.read", params("store" to "prefs:settings"), prefs.entries.size),
        Triple("data.proto.read", params("store" to "datastore:profile.pb"), 30_000),
        Triple("data.files.list", params("path" to "data:/files"), files.entries.size),
        Triple("runtime.threads", JsonObject(emptyMap()), threads.threads.size),
        Triple("runtime.functions", JsonObject(emptyMap()), functions.functions.size),
        Triple("runtime.activities", JsonObject(emptyMap()), activities.activities.size),
        Triple("runtime.navigation", JsonObject(emptyMap()), navigation.hosts.size),
        Triple("state.graph", JsonObject(emptyMap()), graph.nodes.size + graph.transitions.size),
        Triple("state.path", params("from" to "s1"), path.steps.size),
        Triple("timeline.causes", params("event" to "e:1"), chain.nodes.size + chain.links.size),
        Triple("network.list", JsonObject(emptyMap()), bigEntries.size),
        Triple("network.search", params("q" to "match"), bigEntries.size),
        Triple("links.list", JsonObject(emptyMap()), bigEntries.size),
    )

    @TestFactory
    fun `a file target holds the whole answer`(): List<DynamicTest> = fileTargetCases.map { (op, base, items) ->
        DynamicTest.dynamicTest("$op output") {
            val tools = toolsWith(true)
            val file = File(dir, "$op.jsonl")
            val spec = Catalog.agentTools.first { it.name == op }
            val before = BoundHits.shared.records().size
            val out = runBlocking { tools.invoke(spec.toolName, JsonObject(base + ("output" to JsonPrimitive(file.path)))) }
            assertFalse(out.isError, out.text)
            assertEquals(emptyList(), BoundHits.shared.records().drop(before).filter { it.op == op })
            val answer = DtaJson.parseToJsonElement(out.text.substringBefore("\n\n")).jsonObject
            val target = answer["result"]!!.jsonObject["file"]!!.jsonObject
            assertEquals(file.path, target["path"]!!.jsonPrimitive.content)
            val lines = file.readLines()
            assertEquals(file.length(), target["sizeBytes"]!!.jsonPrimitive.content.toLong())
            assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }, target["sha256"]!!.jsonPrimitive.content)
            assertEquals(lines.size - 1, target["items"]!!.jsonPrimitive.content.toInt(), "the item count is the lines after the header")
            if (items > 0) assertEquals(items, lines.size - 1, "every item is in the file")
        }
    }
}
