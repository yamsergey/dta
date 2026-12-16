package io.yamsergey.dta.cli

import io.yamsergey.dta.cli.format.Formatters
import io.yamsergey.dta.cli.format.Style
import io.yamsergey.dta.client.DaemonClient
import io.yamsergey.dta.client.DaemonLauncher
import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.daemon.server.DaemonServer
import io.yamsergey.dta.daemon.server.FakeOperations
import io.yamsergey.dta.daemon.server.FakeSidekick
import io.yamsergey.dta.daemon.server.OperationDispatcher
import io.yamsergey.dta.daemon.server.Selector
import io.yamsergey.dta.daemon.server.StateFile
import io.yamsergey.dta.mcp.McpTools
import io.yamsergey.dta.protocol.layout.*
import io.yamsergey.dta.protocol.ops.AdbInfo
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.ops.DaemonStatus
import io.yamsergey.dta.protocol.ops.VersionIdentity
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import io.yamsergey.dta.protocol.timeline.TimelinePage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 077 T008 (FR-010): the command line's `--json` and an MCP tool give the same parts, ids and statements for the same request
 * (layout, ViewModels, timeline, heap), over the daemon's own dispatcher; and `--json` without a part or file request stays complete.
 */
class PartsParityTest {
    private val identity = VersionIdentity("0.1.0", "2026-10-28T10:00:00Z", 1)
    private val home: File = Files.createTempDirectory("parity").toFile()
    private val state = StateFile(File(home, "daemon"))

    private val tree = LayoutCapture(
        Screen(1080, 2400, 2.6f, "MainActivity"), CaptureSource.SIDEKICK,
        listOf(
            Window(
                type = WindowType.APPLICATION, zOrder = 0,
                root = ViewNode(
                    1, Rect(0, 0, 1080, 2400), "android.widget.FrameLayout", resourceId = "android:id/content",
                    children = (0 until 80).map { r ->
                        ViewNode(
                            1000L + r * 100, Rect(0, r, 1080, r + 40), "androidx.recyclerview.widget.RecyclerView", resourceId = "app:id/row$r",
                            children = (0 until 25).map { c -> ViewNode(1000L + r * 100 + c + 1, Rect(c, r, c + 40, r + 40), "android.widget.TextView", text = "Row $r cell $c with a text that makes the node long", resourceId = "app:id/cell") },
                        )
                    },
                ),
            ),
        ),
    )
    private val allEvents = (1..30).map { i -> TimelineEvent("t:$i", i.toLong(), i * 10L, 1_700_000_000_000 + i, "ui", "ui/toast", title = "Toast $i") }

    private fun json(s: String): JsonElement = DtaJson.parseToJsonElement(s)

    private val fake = object : FakeOperations() {
        override suspend fun layout(serial: String, pkg: String?, filters: LayoutFilter?, detail: DetailLevel, frameworkFrames: Boolean, screen: io.yamsergey.dta.daemon.layout.ScreenRequest?) = tree
        override suspend fun timelineEvents(serial: String, pkg: String, since: String?, sinceMs: Long?, sources: Set<String>, kinds: Set<String>, limit: Int, ignoreSavedFilters: Boolean, spans: Boolean) =
            TimelinePage(allEvents.take(limit), next = "t1:${minOf(limit, allEvents.size)}", more = allEvents.size > limit)
    }.also { ops ->
        ops.sidekick = FakeSidekick { method, _ ->
            when (method) {
                "runtime_viewmodels" -> json(
                    """{"viewModels":[
                      {"id":"v1","className":"app.CartViewModel","key":"vm-1","owner":"activity Main","properties":[
                        {"path":"items","name":"items","kind":"field","type":"ArrayList","short":"List<Item> (12)","part":"v1/items","editable":false},
                        {"path":"total","name":"total","kind":"stateflow","type":"Double","value":12.5,"short":"12.5","editable":true}],"savedState":[]},
                      {"id":"v2","className":"app.AccountViewModel","key":"vm-2","owner":"activity Main","properties":[],"savedState":[]}]}""",
                )
                "runtime_viewmodel" -> json(
                    """{"part":"v1/items","name":"items","type":"ArrayList","kind":"field","short":"List<Item> (12)","value":[1,2,3],"children":[],"offset":0,"total":3}""",
                )
                "runtime_heap_run" -> json("""{"run":"p1","namespaces":["app"]}""")
                "runtime_heap_instances" -> json(
                    """{"className":"app.Cart","total":2,"offset":0,"instances":[{"id":4294967297,"className":"app.Cart","bytes":24},{"id":4294967298,"className":"app.Cart","bytes":24}]}""",
                )
                "runtime_heap_fields" -> json(
                    """{"fields":{"instance":4294967297,"className":"app.Cart","fields":[{"name":"count","declaredIn":"app.Cart","type":"int","value":3},{"name":"next","declaredIn":"app.Cart","type":"app.Next","ref":4294967298,"class":"app.Next"}]}}""",
                )
                else -> error(method)
            }
        }
    }
    private val selector = Selector(fake::devices, fake::apps)
    private val server = DaemonServer(
        identity, state, OperationDispatcher(fake, selector, agents = AgentSettings.inMemory(true)), fake, selector,
        status = { clients -> DaemonStatus(identity, 42, 65_000, home.path, AdbInfo("/sdk/adb", true), clients, fake.devices(), emptyList()) },
        onStop = {},
    ).also { it.start() }

    private val outBytes = ByteArrayOutputStream()
    private val errBytes = ByteArrayOutputStream()
    private val mcpClient: DaemonClient by lazy { runBlocking { DaemonClient.connect(server.port, state.token()!!, ClientKind.MCP, identity) } }
    private val mcp by lazy { McpTools(call = mcpClient::call) }

    @AfterTest
    fun close() {
        runCatching { runBlocking { mcpClient.close() } }
        server.stop(null)
    }

    /** The CLI's `--json` answer's `result`. */
    private fun cli(vararg args: String): JsonObject {
        outBytes.reset(); errBytes.reset()
        val out = PrintStream(outBytes, true)
        val runner = Runner(
            connect = { DaemonLauncher.Connected(DaemonClient.connect(server.port, state.token()!!, ClientKind.CLI, identity), emptyList()) },
            existing = { null }, out = out, err = PrintStream(errBytes, true), formatters = { Formatters(Style.PLAIN) },
        )
        val code = Cli(runner = runner::run, mcp = { 0 }, out = out, err = PrintStream(errBytes, true), cwd = File("/work")).run(arrayOf("--json", *args))
        assertEquals(0, code, errBytes.toString() + outBytes.toString())
        return json(outBytes.toString()).jsonObject["result"]!!.jsonObject
    }

    /** The MCP tool's answer's `result` (the text before the "since your last call" line). */
    private fun mcp(tool: String, args: JsonObject = JsonObject(emptyMap())): JsonObject = runBlocking {
        val outcome = mcp.invoke(tool, args)
        assertFalse(outcome.isError, outcome.text)
        json(outcome.text.substringBefore("\n\n")).jsonObject["result"]!!.jsonObject
    }

    private fun obj(vararg p: Pair<String, JsonElement>) = JsonObject(mapOf(*p))
    private fun str(s: String) = JsonPrimitive(s)

    /**
     * What identifies a moment or a place on this machine is not part of the parts, ids and statements compared; nor is the redaction's
     * `statement` text, which the MCP server renders into the answer (072 D-113) from the same `redaction` data the command line renders as text.
     */
    // D-305: a `how` says how to read on in the words of the surface that asked (`dta layout --node <id>` or `layout_tree node=<id>`); the omitted items it follows are compared.
    private fun stable(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.filterKeys { it !in setOf("capture", "taken", "time", "path", "statement", "sha256", "sizeBytes", "how") }.mapValues { stable(it.value) })
        is JsonArray -> JsonArray(e.map(::stable))
        else -> e
    }

    private fun ids(e: JsonElement, out: MutableList<Long> = mutableListOf()): List<Long> {
        if (e is JsonObject) { (e["id"] as? JsonPrimitive)?.content?.toLongOrNull()?.let { out += it }; e.values.forEach { ids(it, out) } }
        if (e is JsonArray) e.forEach { ids(it, out) }
        return out
    }

    // ---- layout

    @Test
    fun `layout overview and an opened node are the same over the command line and MCP`() {
        val viaCli = cli("layout", "--form", "concise")
        val viaMcp = mcp("layout_tree")
        assertEquals(stable(viaCli), stable(viaMcp), "overview")
        assertNotNull(viaCli["omitted"], "the overview says what it left out")
        val open = viaCli["omitted"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(stable(cli("layout", "--node", open)), stable(mcp("layout_tree", obj("node" to JsonPrimitive(open.toLong())))), "opened node $open")
    }

    @Test
    fun `layout json without a part request is the whole tree`() {
        val whole = cli("layout")
        assertEquals(null, whole["omitted"], "nothing is left out")
        assertEquals(1 + 80 + 80 * 25, ids(whole["windows"]!!).size)
    }

    // ---- ViewModels

    @Test
    fun `viewmodels listing, an opened part and the file are the same over the command line and MCP`() {
        assertEquals(stable(cli("runtime", "viewmodels", "--form", "concise")), stable(mcp("runtime_viewmodels")), "listing")
        assertEquals(stable(cli("runtime", "viewmodel", "v1/items")), stable(mcp("runtime_viewmodel", obj("part" to str("v1/items")))), "part")
        val a = File(home, "vm-cli.jsonl"); val b = File(home, "vm-mcp.jsonl")
        val viaCli = cli("runtime", "viewmodels", "--output", a.path)
        val viaMcp = mcp("runtime_viewmodels", obj("output" to str(b.path)))
        assertEquals(stable(viaCli), stable(viaMcp), "file answer")
        assertEquals(a.readLines().drop(1), b.readLines().drop(1), "the same items in the file")
        assertEquals(viaCli["file"]!!.jsonObject["items"], viaMcp["file"]!!.jsonObject["items"])
    }

    @Test
    fun `viewmodels json without a request is the complete listing with values`() {
        val whole = cli("runtime", "viewmodels")
        assertEquals(2, whole["viewModels"]!!.jsonArray.size)
        // D-238: the listing is in one order (owner, class, key, id): the Account ViewModel comes before the Cart one.
        assertTrue("value" in whole["viewModels"]!!.jsonArray.single { it.jsonObject["id"]!!.jsonPrimitive.content == "v1" }.jsonObject["properties"]!!.jsonArray[1].jsonObject, whole.toString())
    }

    // ---- timeline

    @Test
    fun `timeline compact and the file are the same over the command line and MCP`() {
        assertEquals(stable(cli("timeline", "events", "--compact")), stable(mcp("timeline_events", obj("compact" to JsonPrimitive(true)))), "compact")
        val a = File(home, "tl-cli.jsonl"); val b = File(home, "tl-mcp.jsonl")
        val viaCli = cli("timeline", "events", "--output", a.path)
        val viaMcp = mcp("timeline_events", obj("output" to str(b.path)))
        assertEquals(stable(viaCli), stable(viaMcp), "file answer")
        assertEquals(a.readLines().drop(1), b.readLines().drop(1))
    }

    @Test
    fun `timeline json without a request lists every event`() {
        assertEquals(30, cli("timeline", "events", "--limit", "30")["events"]!!.jsonArray.size)
    }

    // ---- heap

    @Test
    fun `heap instances and fields (ids as references) are the same over the command line and MCP`() {
        assertEquals(stable(cli("runtime", "heap", "instances", "app.Cart")), stable(mcp("runtime_heap_instances", obj("class" to str("app.Cart")))), "instances")
        val viaCli = cli("runtime", "heap", "fields", "4294967297", "--values")
        val viaMcp = mcp("runtime_heap_fields", obj("instance" to JsonPrimitive(4294967297L), "values" to JsonPrimitive(true)))
        assertEquals(stable(viaCli), stable(viaMcp), "fields")
        assertTrue("4294967298" in viaCli.toString(), "a reference carries its id: $viaCli")
    }
}
