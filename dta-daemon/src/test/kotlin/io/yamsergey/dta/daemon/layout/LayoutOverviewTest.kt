package io.yamsergey.dta.daemon.layout

import io.yamsergey.dta.daemon.server.ClientException
import io.yamsergey.dta.daemon.server.ClientKey
import io.yamsergey.dta.daemon.server.FakeOperations
import io.yamsergey.dta.daemon.server.OperationDispatcher
import io.yamsergey.dta.daemon.server.Selector
import io.yamsergey.dta.protocol.layout.ChainDelta
import io.yamsergey.dta.protocol.layout.ComposeNode
import io.yamsergey.dta.protocol.layout.DetailLevel
import io.yamsergey.dta.protocol.layout.Frame
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.LayoutFilter
import io.yamsergey.dta.protocol.layout.Node
import io.yamsergey.dta.protocol.layout.walk
import io.yamsergey.dta.protocol.ops.ClientErrorCodes
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 077 B2 (R4, FR-004, FR-012, FR-013, SC-003): the overview and its openings on the recorded 186-node broker list, through the dispatcher. */
class LayoutOverviewTest {
    private fun fixture(name: String): LayoutCapture {
        val text = checkNotNull(javaClass.getResource("/layout/chains/$name.json")) { "fixture $name" }.readText()
        return DtaJson.decodeFromJsonElement(LayoutCapture.serializer(), DtaJson.parseToJsonElement(text).jsonObject.getValue("result"))
    }

    private val list = fixture("broker-list")
    private val listFw = fixture("broker-list-fw")
    private val weather = fixture("weather-main")

    /** The screen the fake app shows; tests swap it. */
    private var screen = list
    private var asked = 0
    private var lastFramework = false
    private var filtered: LayoutCapture? = null

    private val fake = object : FakeOperations() {
        override suspend fun layout(serial: String, pkg: String?, filters: LayoutFilter?, detail: DetailLevel, frameworkFrames: Boolean, screen: io.yamsergey.dta.daemon.layout.ScreenRequest?): LayoutCapture {
            asked++
            lastFramework = frameworkFrames
            // The sidekick sends deltas; the daemon rebuilds them on receipt (B1), so the library sees full chains.
            return filtered?.takeIf { filters != null } ?: this@LayoutOverviewTest.screen
        }
    }
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps))

    private val agent = ClientKey(ClientKind.MCP, "conn-1", null)
    private val otherAgent = ClientKey(ClientKind.MCP, "conn-2", null)
    private val plugin = ClientKey(ClientKind.IDE, "conn-3", null)
    private val cli = ClientKey(ClientKind.CLI, null, null)

    private fun kindOf(key: ClientKey) = key.kind

    private fun ask(key: ClientKey, vararg params: Pair<String, Any>): JsonObject = runBlocking {
        val p = buildJsonObject {
            put("detail", "composition")
            for ((k, v) in params) when (v) {
                is Long -> put(k, v); is Int -> put(k, v); is Boolean -> put(k, v); is List<*> -> put(k, buildJsonArray { v.forEach { add(JsonPrimitive(it as String)) } }); else -> put(k, v.toString())
            }
        }
        dispatcher.dispatch("layout.tree", p, kindOf(key), key).result.jsonObject
    }

    private fun capture(o: JsonObject) = DtaJson.decodeFromJsonElement(LayoutCapture.serializer(), o)
    private fun nodes(c: LayoutCapture): List<Node> = c.windows.flatMap { it.root.walk().toList() }
    private fun ids(c: LayoutCapture) = nodes(c).mapNotNull { it.id }.toSet()
    private fun bytes(o: JsonObject) = DtaJson.encodeToString(Selected.serializer(), Selected(null, o)).toByteArray().size
    private val total = list.windows.sumOf { w -> w.root.walk().count() }

    @Test
    fun `an agent's overview fits half the bound and every branch it leaves out says how many nodes and which id opens it`() {
        val raw = ask(agent)
        assertTrue(bytes(raw) <= 32_768, "overview is ${bytes(raw)} bytes")
        val c = capture(raw)
        assertTrue(total > 150)
        val shown = nodes(c)
        assertTrue(shown.size < total, "a tree this size is not shown whole")
        for (n in shown) {
            assertNotNull(n.childCount, "node ${n.id}: childCount"); assertNotNull(n.subtreeSize, "node ${n.id}: subtreeSize")
        }
        val omitted = c.omitted.orEmpty()
        assertTrue(omitted.isNotEmpty())
        val byId = shown.associateBy { it.id }
        for (o in omitted) {
            assertEquals("children", o.kind)
            val node = byId.getValue(o.id)
            assertEquals(true, node.childrenOmitted, "node ${o.id}")
            assertEquals(node.subtreeSize!! - 1, o.count, "the count is what lies below the node")
        }
        assertEquals(total, shown.size + omitted.sumOf { it.count!! }, "shown + left out = the whole tree")
        assertTrue("node" in c.how.orEmpty(), c.how)
        assertNotNull(c.capture?.taken)
        assertEquals("yours", c.capture?.owner)
    }

    @Test
    fun `opening every left-out id reaches all nodes in at most five calls, each opening inside the bound`() {
        val seen = ids(capture(ask(agent))).toMutableSet()
        var frontier = capture(ask(agent)).omitted.orEmpty().map { it.id!! }
        var calls = 0
        var rounds = 0
        while (frontier.isNotEmpty()) {
            rounds++
            val next = ArrayList<Long>()
            for (id in frontier) {
                val raw = ask(agent, "node" to id, "depth" to 3)
                calls++
                assertTrue(bytes(raw) <= 65_536, "opening $id: ${bytes(raw)} bytes")
                val c = capture(raw)
                seen += ids(c)
                next += c.omitted.orEmpty().map { it.id!! }
            }
            frontier = next
        }
        assertEquals(ids(list) , seen)
        assertTrue(rounds <= 5, "$rounds rounds of openings (SC-003)")
        assertTrue(calls < 100)
    }

    @Test
    fun `an opening is the subtree under the id, its root carries the full chain, and no call points outside the answer`() {
        val overview = capture(ask(agent))
        for (o in overview.omitted.orEmpty().take(15)) {
            val c = capture(ask(agent, "node" to o.id!!, "depth" to 3))
            val root = c.windows.single().root
            assertEquals(o.id, root.id)
            if (root is ComposeNode && root.callChain != null) assertEquals(true, root.chainBase, "root ${root.id}")
            val inside = ids(c)
            for (n in nodes(c)) (n as? ComposeNode)?.sameCallAs?.let { assertTrue(it in inside, "node ${n.id} points to $it outside the answer") }
        }
    }

    @Test
    fun `a call whose parameters sit outside the answer takes them at the subtree root`() {
        // Find a node whose parameters live on another node (sameCallAs) and open that node alone: its parameters are inlined.
        val pointer = list.windows.flatMap { it.root.walk().toList() }.filterIsInstance<ComposeNode>().first { it.sameCallAs != null }
        asked = 0
        ask(agent)
        val c = capture(ask(agent, "node" to pointer.id!!, "depth" to 1))
        val root = c.windows.single().root as ComposeNode
        val owner = list.windows.flatMap { it.root.walk().toList() }.filterIsInstance<ComposeNode>().first { it.id == pointer.sameCallAs }
        assertNull(root.sameCallAs)
        assertEquals(owner.parameters, root.parameters)
    }

    @Test
    fun `the answer is the client's own capture, and another client's capture (the plugin's refresh included) changes nothing for it`() {
        val mine = capture(ask(agent))
        val id = mine.omitted!!.first().id!!
        screen = weather
        repeat(3) { ask(plugin, "form" to "detailed") }
        ask(otherAgent)
        ask(cli)
        screen = list
        val opened = capture(ask(agent, "node" to id, "depth" to 40))
        assertEquals(mine.capture?.taken, opened.capture?.taken, "from the capture the overview came from")
        assertEquals(mine.omitted!!.first().count!! + 1, nodes(opened).size)
        assertEquals(6, asked, "an opening takes no capture (6 were taken before it)")
    }

    @Test
    fun `an id the client's capture does not hold is NOT_FOUND saying so and what to call`() {
        ask(agent)
        val e = assertFailsWith<ClientException> { ask(agent, "node" to 987_654_321L) }
        assertEquals(ClientErrorCodes.NOT_FOUND, e.code)
        assertTrue("987654321" in e.message!! && "your last capture" in e.message!! && "layout.tree" in e.message!!, e.message)
        // The same client's new capture replaces the old one.
        screen = weather
        val now = capture(ask(agent))
        val old = (ids(list) - ids(now)).first()
        screen = list
        assertFailsWith<ClientException> { ask(agent, "node" to old) }
    }

    @Test
    fun `a client that has no capture, or whose app ended, is told the process ended and how to get a new overview`() {
        val e = assertFailsWith<ClientException> { ask(otherAgent, "node" to 5L) }
        assertEquals(ClientErrorCodes.NOT_FOUND, e.code)
        assertTrue("process" in e.message!! && "layout.tree" in e.message!!, e.message)
    }

    @Test
    fun `the plugin and the command line's JSON get the complete tree with no statement of left-out parts, as deltas`() {
        for (key in listOf(plugin, cli)) {
            val c = capture(ask(key))
            assertEquals(ids(list), ids(c), "complete for $key")
            assertNull(c.omitted)
            assertNull(c.how)
            val rebuilt = c.windows.map { ChainDelta.rebuild(it.root) }
            assertEquals(list.windows.map { it.root }, rebuilt, "the chains rebuild to the captured ones")
            assertTrue(nodes(c).filterIsInstance<ComposeNode>().any { it.callChain?.isEmpty() == true || it.chainBase == true })
        }
    }

    @Test
    fun `form decides for a client, concise gives the overview to the command line and detailed what fits the bound to an agent (D-237)`() {
        assertNotNull(capture(ask(cli, "form" to "concise")).omitted)
        assertNotNull(capture(ask(agent, "form" to "detailed")).omitted, "a tree that does not fit the bound is fitted, with what is left out")
    }

    @Test
    fun `a package filter keeps only that package's frames, says so, and asks the app for framework frames`() {
        screen = list
        val app = "io.yamsergey.dta.apps.broker"
        val c = capture(ask(plugin, "framePackages" to listOf(app), "frameworkFrames" to false))
        assertTrue(lastFramework, "the library frames are asked for so that a library package can be named")
        val chains = nodes(c).filterIsInstance<ComposeNode>().filter { it.callChain != null }
        assertTrue(chains.isNotEmpty())
        assertTrue(chains.all { it.chainFiltered == true })
        val rebuilt = c.windows.map { ChainDelta.rebuild(it.root) }.flatMap { it.walk().toList() }.filterIsInstance<ComposeNode>()
        rebuilt.flatMap { it.callChain.orEmpty() }.forEach { assertTrue(it.packageName?.startsWith(app) == true, "${it.name} ${it.packageName}") }
    }

    @Test
    fun `an opening can filter frames too`() {
        screen = listFw
        val c0 = capture(ask(agent, "frameworkFrames" to true))
        val id = c0.omitted!!.first().id!!
        val c = capture(ask(agent, "node" to id, "framePackages" to listOf("io.yamsergey.dta.apps.broker")))
        assertTrue(nodes(c).filterIsInstance<ComposeNode>().filter { it.callChain != null }.all { it.chainFiltered == true })
    }

    @Test
    fun `a filter that matches nothing says what was searched and that nothing matched`() {
        filtered = LayoutCapture(list.screen, list.source, emptyList(), filtersApplied = true, matches = emptyList())
        val c = capture(ask(agent, "text" to "qa-no-such-text-7c1"))
        assertEquals(emptyList(), c.matches)
        assertTrue("qa-no-such-text-7c1" in c.how.orEmpty() && "no node matched" in c.how.orEmpty(), c.how)
    }

    /** D-268 (077 FR-008, constitution X): a filter with many matches is the leading matches within the budget and what was left out, not the bound's cut. */
    @Test
    fun `a filter with more matches than fit says how many it left out and how to narrow or get all`() {
        val n = list.windows.single().root.walk().filterIsInstance<ComposeNode>().first { it.callChain != null }
        val many = (1..400).map { io.yamsergey.dta.protocol.layout.Match(0, n.copy(id = 1000L + it, children = emptyList())) }
        filtered = LayoutCapture(list.screen, list.source, emptyList(), filtersApplied = true, matches = many)
        val agentAnswer = ask(agent, "type" to "ListItem")
        assertTrue(agentAnswer.toString().toByteArray().size <= LayoutOverview.BUDGET + 2048, "${agentAnswer.toString().length}")
        val c = capture(agentAnswer)
        val kept = c.matches!!.size
        assertTrue(kept in 1 until 400, "$kept")
        assertEquals(1001L, c.matches!!.first().node.id, "the leading matches stay")
        val item = c.omitted!!.single()
        assertEquals("items", item.kind); assertEquals(400 - kept, item.count)
        assertTrue("type" in c.how.orEmpty() && "output=" in c.how.orEmpty(), c.how)
        // The plugin reads every match.
        assertEquals(400, capture(ask(plugin, "type" to "ListItem")).matches!!.size)
    }

    /** D-268 (077 FR-006, contracts/answers.md): with output a filter's answer is the file target plus statements, and the file holds every match. */
    @Test
    fun `a filter with output writes every match to the file and answers the file target, small`() {
        val n = list.windows.single().root.walk().filterIsInstance<ComposeNode>().first { it.callChain != null }
        val many = (1..400).map { io.yamsergey.dta.protocol.layout.Match(0, n.copy(id = 1000L + it, children = emptyList())) }
        filtered = LayoutCapture(list.screen, list.source, emptyList(), filtersApplied = true, matches = many)
        val file = java.io.File.createTempFile("matches", ".jsonl").also { it.deleteOnExit() }
        val answer = ask(agent, "type" to "ListItem", "output" to file.path)
        assertTrue(answer.toString().toByteArray().size < 4096, "${answer.toString().length}")
        assertNull(answer["matches"], "the matches are in the file, not beside it")
        val target = answer["file"]!!.jsonObject
        assertEquals(400, target["items"]!!.jsonPrimitive.content.toInt())
        val lines = file.readLines().filter { it.isNotBlank() }
        assertEquals(401, lines.size, "a header, then a match a line")
        val ids = lines.drop(1).map { DtaJson.parseToJsonElement(it).jsonObject["node"]!!.jsonObject["id"]!!.jsonPrimitive.content.toLong() }
        assertEquals((1..400).map { 1000L + it }, ids)
    }

    @Test
    fun `a filter and a node together are refused, naming both`() {
        ask(agent)
        val e = assertFailsWith<ClientException> { ask(agent, "node" to 5L, "text" to "x") }
        assertTrue("node" in e.message!! && "text" in e.message!!, e.message)
    }

    @Test
    fun `a full capture's matches carry full chains as their own base`() {
        val n = list.windows.single().root.walk().filterIsInstance<ComposeNode>().first { it.callChain != null }
        filtered = LayoutCapture(list.screen, list.source, emptyList(), filtersApplied = true, matches = listOf(io.yamsergey.dta.protocol.layout.Match(0, n.copy(children = emptyList()))))
        val m = capture(ask(plugin, "text" to "x")).matches!!.single().node as ComposeNode
        assertEquals(true, m.chainBase)
        assertEquals(n.callChain, m.callChain)
        assertNotEquals(emptyList<Frame>(), m.callChain)
    }

    private fun select(key: ClientKey, vararg ids: Long): JsonObject = runBlocking {
        val p = buildJsonObject { put("ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it.toString())) } }) }
        dispatcher.dispatch("layout.select", p, kindOf(key), key).result.jsonObject
    }

    /** D-236 (077 FR-013, 055): an agent selects by ids of its own last capture, whatever another client captured since. */
    @Test
    fun `an agent selects by an id of its own capture, and an id it does not hold is refused with the selection kept`() {
        screen = list
        val mine = ids(capture(ask(agent)))
        screen = weather
        ask(plugin)
        val own = (mine - ids(weather.let { c -> c })).first()
        val chosen = select(agent, own)
        assertEquals(own.toString(), (chosen["elements"] as kotlinx.serialization.json.JsonArray).single().jsonObject["node"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        val other = (ids(weather) - mine).first()
        val e = assertFailsWith<ClientException> { select(agent, other) }
        assertEquals(io.yamsergey.dta.protocol.ops.ClientErrorCodes.NOT_FOUND, e.code)
        assertTrue("$other" in e.message!! && "layout.tree" in e.message!!, e.message)
        val kept = runBlocking { dispatcher.dispatch("layout.selection", buildJsonObject { }, kindOf(agent), agent).result.jsonObject }
        assertEquals(1, (kept["elements"] as kotlinx.serialization.json.JsonArray).size, "a refused select changes nothing")
    }

    /** D-237 (077 R4): a detailed read over MCP of a tree that does not fit the bound is the levels that fit and what was left out, never the bound's cut; the CLI's and the plugin's detailed read stays whole. */
    @Test
    fun `form detailed over MCP is fitted to the bound and says what it left out, the plugin and the command line get the whole tree`() {
        screen = list
        val raw = ask(agent, "form" to "detailed")
        assertTrue(bytes(raw) <= 65_536, "detailed over MCP is ${bytes(raw)} bytes")
        val c = capture(raw)
        val left = c.omitted.orEmpty().sumOf { it.count ?: 0 }
        assertEquals(total, nodes(c).size + left, "shown plus left out is the whole tree")
        assertTrue(left > 0 && c.how.orEmpty().isNotBlank(), "it says how to read what is left out")
        assertEquals(total, nodes(capture(ask(cli, "form" to "detailed"))).size)
        assertEquals(total, nodes(capture(ask(plugin, "form" to "detailed"))).size)
    }
}
