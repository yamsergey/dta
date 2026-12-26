package io.yamsergey.dta.daemon.server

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
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OperationDispatcherTest {

    private val fake = FakeOperations()
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps))

    /** As the plugin's own views ask: never redacted (feature 072; AgentRedactionRoutingTest covers the agent kinds). */
    private fun call(method: String, params: JsonObject? = null) = runBlocking { dispatcher.dispatch(method, params, io.yamsergey.dta.protocol.ops.ClientKind.IDE) }

    @Test
    fun `results carry the selection`() {
        val selected = call("network.clear")
        assertEquals("emulator-5554", selected.selection!!.device)
        assertEquals("com.example.shop", selected.selection!!.app)
        assertEquals(3, selected.result.jsonObject["clearedEntries"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `flat list params become the library query`() {
        call("network.list", buildJsonObject {
            put("url", "auth"); put("status", "4xx"); put("limit", 5); put("order", "oldest-first")
            putJsonArray("kinds") { add("http") }
        })
        val q = fake.lastQuery!!
        assertEquals("auth", q.filter!!.url)
        assertEquals("4xx", q.filter!!.status)
        assertEquals(listOf(EntryKind.HTTP), q.filter!!.kinds)
        assertEquals(5, q.limit)
        assertEquals(Order.OLDEST_FIRST, q.order)
        assertFalse(q.redact, "the connection decides, not the call (072)")
    }

    @Test
    fun `invalid values are refused naming the parameter`() {
        val e = assertFailsWith<ClientException> { call("network.list", buildJsonObject { put("status", "teapot") }) }
        assertEquals(ErrorCodes.INVALID_PARAMS, e.code)
        assertTrue("status" in e.message!!, e.message)
        val unknown = assertFailsWith<ClientException> { call("network.list", buildJsonObject { put("colour", "red") }) }
        assertTrue("colour" in unknown.message!! && "url" in unknown.message!!, unknown.message)
        val type = assertFailsWith<ClientException> { call("network.list", buildJsonObject { put("limit", "many") }) }
        assertTrue("limit" in type.message!!, type.message)
        val missing = assertFailsWith<ClientException> { call("network.entry") }
        assertTrue("id" in missing.message!!, missing.message)
    }

    @Test
    fun `the plugin's selection is read back with who made it, and cleared (055)`() {
        val element = """[{"node":{"kind":"compose","id":160,"name":"Button","bounds":{"left":0,"top":0,"right":10,"bottom":10}},"path":["Root","Button"],"capturedAt":1}]"""
        runBlocking { dispatcher.dispatch("layout.select", buildJsonObject { put("elements", element) }, client = io.yamsergey.dta.protocol.ops.ClientKind.IDE) }
        val read = call("layout.selection").result.jsonObject
        assertEquals("plugin", read["changedBy"]!!.jsonPrimitive.content)
        assertEquals("not-checked", read["elements"]!!.jsonArray.single().jsonObject["now"]!!.jsonPrimitive.content)
        call("layout.select", buildJsonObject { put("mode", "clear") })
        assertEquals(null, call("layout.selection").result.jsonObject["elements"]?.jsonArray?.takeIf { it.isNotEmpty() })
        val bad = assertFailsWith<ClientException> { call("layout.select", buildJsonObject { putJsonArray("ids") { add("x1") } }) }
        assertEquals(ErrorCodes.INVALID_PARAMS, bad.code)
    }

    @Test
    fun `unknown method`() {
        assertEquals(ErrorCodes.METHOD_NOT_FOUND, assertFailsWith<ClientException> { call("network.teleport") }.code)
    }

    @Test
    fun `layout maps detail and filters, and falls back without an app`() {
        call("layout.tree", buildJsonObject { put("detail", "composition"); put("text", "Pay") })
        assertEquals("com.example.shop", fake.lastLayout!!.first)
        assertEquals(LayoutFilter(text = "Pay"), fake.lastLayout!!.second)
        assertEquals(DetailLevel.COMPOSITION, fake.lastLayout!!.third)
    }

    @Test
    fun `the timeline is read with a cursor, filters and a limit`() {
        call("timeline.events", buildJsonObject {
            put("since", "s:3"); put("sinceMs", 5L); put("limit", 20)
            put("sources", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("ui")) })
            put("kinds", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("ui/toast")) })
        })
        assertEquals(listOf("s:3", 5L, setOf("ui"), setOf("ui/toast"), 20, false), fake.lastTimeline)
        call("timeline.events")
        assertEquals(listOf(null, null, emptySet<String>(), emptySet<String>(), 100, false), fake.lastTimeline)
    }

    @Test
    fun `every timeline answer takes Network's opt-out from its saved filters (065)`() {
        val off = buildJsonObject { put("ignoreSavedFilters", true) }
        call("timeline.events", off)
        assertEquals(true, fake.lastTimeline!!.last())
        call("timeline.sequence", off)
        assertEquals(true, fake.lastTimeline!!.last())
        call("timeline.causes", buildJsonObject { put("event", "7:6"); put("ignoreSavedFilters", true) })
        assertEquals(true, fake.lastTimeline!!.last())
        call("timeline.hidden", off)
        assertEquals(listOf<Any?>(true), fake.lastTimeline)
        call("timeline.hidden")
        assertEquals(listOf<Any?>(false), fake.lastTimeline)
    }

    @Test
    fun `the sequence takes a limit within bounds, a query and a start`() {
        call("timeline.sequence", buildJsonObject { put("limit", 5); put("q", "status:5xx"); put("sinceMs", 9L) })
        assertEquals(listOf<Any?>(5, "status:5xx", 9L, null), fake.lastTimeline)
        call("timeline.sequence")
        assertEquals(listOf<Any?>(200, null, null, null), fake.lastTimeline)
        assertTrue(runCatching { call("timeline.sequence", buildJsonObject { put("limit", 0) }) }.exceptionOrNull() != null, "limit 0")
    }

    @Test
    fun `flows go through their operations, an unknown one is not found`() {
        call("timeline.sequence", buildJsonObject { put("flow", "f1") })
        assertEquals(listOf<Any?>(200, null, null, "f1"), fake.lastTimeline)
        assertEquals(ClientErrorCodes.NOT_FOUND, assertFailsWith<ClientException> { call("timeline.sequence", buildJsonObject { put("flow", "gone") }) }.code)
        val started = call("timeline.flow.start", buildJsonObject { put("name", "Buy ACME") }).result as JsonObject
        assertEquals("Buy ACME", started["flow"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("Flow 1", (call("timeline.flow.start").result as JsonObject)["flow"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(9L, (call("timeline.flow.end").result as JsonObject)["endMs"]!!.jsonPrimitive.content.toLong())
        assertEquals(1, (call("timeline.flow.list").result as JsonObject)["flows"]!!.jsonArray.size)
        assertEquals("New", (call("timeline.flow.rename", buildJsonObject { put("flow", "f1"); put("name", "New") }).result as JsonObject)["name"]!!.jsonPrimitive.content)
        assertEquals(ErrorCodes.INVALID_PARAMS, assertFailsWith<ClientException> { call("timeline.flow.rename", buildJsonObject { put("flow", "f1") }) }.code)
        assertEquals(ClientErrorCodes.NOT_FOUND, assertFailsWith<ClientException> { call("timeline.flow.rename", buildJsonObject { put("flow", "gone"); put("name", "x") }) }.code)
        assertEquals("f1", (call("timeline.flow.remove", buildJsonObject { put("flow", "f1") }).result as JsonObject)["removed"]!!.jsonPrimitive.content)
        assertEquals(ClientErrorCodes.NOT_FOUND, assertFailsWith<ClientException> { call("timeline.flow.remove", buildJsonObject { put("flow", "gone") }) }.code)
    }

    @Test
    fun `causes take a direction, depth and inferred, and an unknown event is not found`() {
        call("timeline.causes", buildJsonObject { put("event", "7:6"); put("direction", "effects"); put("depth", 3); put("inferred", true) })
        assertEquals(listOf("7:6", io.yamsergey.dta.protocol.timeline.ChainDirection.EFFECTS, 3, true, false), fake.lastTimeline)
        call("timeline.causes", buildJsonObject { put("event", "7:6") })
        assertEquals(listOf("7:6", io.yamsergey.dta.protocol.timeline.ChainDirection.CAUSES, 8, false, false), fake.lastTimeline)
        val failure = runCatching { call("timeline.causes", buildJsonObject { put("event", "gone") }) }.exceptionOrNull()
        assertTrue(failure != null, "not found")
    }

    @Test
    fun `state graph takes facets and a minimum hold`() {
        call("state.graph", buildJsonObject {
            put("facets", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("app.cart")) })
            put("minHoldMs", 200L)
        })
        assertEquals(listOf(listOf("app.cart"), 200L, false), fake.lastTimeline)
        call("state.current")
        call("state.path", buildJsonObject { put("from", "items") })
        assertTrue("stateCurrent" in fake.calls && "statePath" in fake.calls)
    }

    @Test
    fun `layout takes the screen only when asked, inline or to a file`() {
        call("layout.tree")
        assertEquals(null, fake.lastScreen)
        call("layout.tree", buildJsonObject { put("screen", true) })
        assertEquals(io.yamsergey.dta.daemon.layout.ScreenRequest(null), fake.lastScreen)
        call("layout.tree", buildJsonObject { put("screenOutput", "/tmp/s.png") })
        assertEquals(io.yamsergey.dta.daemon.layout.ScreenRequest("/tmp/s.png"), fake.lastScreen)
    }

    @Test
    fun `body part defaults by entry kind and output goes to a file`() {
        call("network.body", buildJsonObject { put("id", "r1-1:3") })
        assertEquals(BodyPart.RESPONSE, fake.lastBody!!.first)
        fake.entryKind = EntryKind.WS_MESSAGE
        call("network.body", buildJsonObject { put("id", "r1-1:4"); put("output", "/tmp/b.bin"); put("raw", true) })
        assertEquals(BodyPart.MESSAGE, fake.lastBody!!.first)
        assertEquals(BodyOutput.File("/tmp/b.bin", decoded = false, structured = false), fake.lastBody!!.second)
    }

    @Test
    fun `library failures become client errors with the next step`() {
        fake.entryFailure = SidekickRpcException(ErrorCodes.INVALID_PARAMS, "unknown entry id r1-1:99; it may have been evicted")
        assertEquals(ClientErrorCodes.NOT_FOUND, assertFailsWith<ClientException> { call("network.entry", buildJsonObject { put("id", "r1-1:99") }) }.code)

        fake.bodyFailure = BodyNotDecodedException(DecodingInfo(DecodingOutcome.NOT_DECODED, reason = "no schema maps it"))
        val notDecoded = assertFailsWith<ClientException> { call("network.body", buildJsonObject { put("id", "r1-1:1"); put("part", "response") }) }
        assertEquals(ClientErrorCodes.NOT_AVAILABLE, notDecoded.code)

        fake.bodyFailure = io.yamsergey.dta.daemon.adb.AppNotRunningException("com.android.settings is not running on emulator-5554 — launch it first")
        assertEquals(ClientErrorCodes.NOT_AVAILABLE, assertFailsWith<ClientException> { call("network.body", buildJsonObject { put("id", "r1-1:1"); put("part", "response") }) }.code)

        fake.bodyFailure = ConnectException("cannot reach sidekick")
        val noDta = assertFailsWith<ClientException> { call("network.body", buildJsonObject { put("id", "r1-1:1"); put("part", "response") }) }
        assertEquals(ClientErrorCodes.NOT_AVAILABLE, noDta.code)
        assertTrue("DTA" in noDta.message!!, noDta.message)
    }

    /** 079 US6, FR-008: a live call on a frozen app fails at once with the paused sentence, not "built with DTA". */
    @Test
    fun `a paused app is not available with reason paused and the exact text`() {
        for (pkg in io.yamsergey.dta.daemon.FIXTURE_PACKAGES) {
            val text = "$pkg is paused by Android in the background (cached). It resumes when the app is opened; network history is still answered from the copy."
            fake.bodyFailure = io.yamsergey.dta.daemon.adb.AppPausedException(pkg)
            val e = assertFailsWith<ClientException> { call("network.body", buildJsonObject { put("id", "r1-1:1"); put("part", "response") }) }
            assertEquals(ClientErrorCodes.NOT_AVAILABLE, e.code, pkg)
            assertEquals(text, e.message, pkg)
            assertFalse("built with DTA" in e.message!!, pkg)
            assertEquals("paused", e.data!!["reason"]!!.jsonPrimitive.content, pkg)
        }
    }

    @Test
    fun `an incompatible sidekick version is told as it is, without asking whether the app has DTA`() {
        val text = "the app's dta-sidekick 0.9.39 is an older, incompatible build; this daemon is 0.10.0 — remove the explicit dta-sidekick dependency; then rebuild"
        fake.bodyFailure = io.yamsergey.dta.daemon.connection.VersionIncompatibleException(text)
        val e = assertFailsWith<ClientException> { call("network.body", buildJsonObject { put("id", "r1-1:1"); put("part", "response") }) }
        assertEquals(ClientErrorCodes.NOT_AVAILABLE, e.code)
        assertEquals(text, e.message)
    }

    @Test
    fun `a websocket push forwards its params and returns the delivery`() {
        val result = call("network.ws.push", buildJsonObject { put("connection", "r1-1:4"); put("text", "hi"); put("waitMs", 250) })
        assertTrue("push:r1-1:4|hi|null|250" in fake.calls, fake.calls.toString())
        assertEquals("reading-thread", (result.result as kotlinx.serialization.json.JsonObject)["delivery"]!!.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        call("network.ws.push", buildJsonObject { put("base64", "AQ==") })
        assertTrue("push:null|null|AQ==|null" in fake.calls, fake.calls.toString())
    }

    @Test
    fun `a script list with no script still has its scripts and order`() {
        val written = io.yamsergey.dta.protocol.rpc.DtaJson.encodeToString(io.yamsergey.dta.protocol.network.ScriptList.serializer(), io.yamsergey.dta.protocol.network.ScriptList())
        assertEquals("""{"scripts":[],"order":[]}""", written)
    }

    @Test
    fun `the script list operations reach the daemon with their ids, names and origins`() {
        call("network.script.set", buildJsonObject { put("source", "function onRequest(r) {}"); put("name", "mine"); put("origin", "rule"); put("id", "abc") })
        assertTrue("script-name:mine:RULE:abc" in fake.calls, fake.calls.toString())
        assertEquals("s1", call("network.script.list", buildJsonObject { }).result.jsonObject["order"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("src", call("network.script.status", buildJsonObject { put("id", "s1") }).result.jsonObject["source"]!!.jsonPrimitive.content)
        call("network.script.enable", buildJsonObject { put("id", "s1"); put("off", true) })
        call("network.script.enable", buildJsonObject { put("id", "s2") })
        assertTrue("script-enable:s1:false" in fake.calls && "script-enable:s2:true" in fake.calls, fake.calls.toString())
        assertEquals(true, call("network.script.remove", buildJsonObject { put("id", "s1") }).result.jsonObject["removed"]!!.jsonPrimitive.boolean)
        assertEquals(2, call("network.script.clear", buildJsonObject { put("origin", "rule") }).result.jsonObject["removed"]!!.jsonPrimitive.int)
        assertTrue("script-clear:RULE" in fake.calls, fake.calls.toString())
        assertFailsWith<ClientException> { call("network.script.clear", buildJsonObject { put("origin", "robot") }) }
    }

    @Test
    fun `script and schema inputs are read from paths on this machine`() {
        val dir = Files.createTempDirectory("dta-ops").toFile()
        val script = File(dir, "s.js").apply { writeText("function onRequest(r) { return r }") }
        call("network.script.set", buildJsonObject { put("path", script.absolutePath) })
        assertTrue("script:function onRequest(r) { return r }" in fake.calls)
        assertTrue("script-name:s.js:USER:-" in fake.calls, "the list names a script from a file by the file's name: ${fake.calls}")

        File(dir, "proto/fixture/v1").mkdirs()
        File(dir, "proto/order.proto").writeText("syntax = \"proto3\";")
        File(dir, "proto/fixture/v1/common.proto").writeText("syntax = \"proto3\";")
        call("network.schema.add", buildJsonObject {
            put("name", "shop")
            putJsonArray("paths") { add(File(dir, "proto").absolutePath) }
        })
        val sources = (fake.lastSchemaInput as SchemaInput.ProtoSources).files
        assertEquals(setOf("order.proto", "fixture/v1/common.proto"), sources.keys)

        val desc = File(dir, "set.pb").apply { writeBytes(byteArrayOf(10, 2, 1, 2)) }
        call("network.schema.add", buildJsonObject { put("name", "bin"); putJsonArray("paths") { add(desc.absolutePath) } })
        assertTrue(fake.lastSchemaInput is SchemaInput.DescriptorSet)

        val e = assertFailsWith<ClientException> { call("network.script.set", buildJsonObject { }) }
        assertTrue("source" in e.message!! && "path" in e.message!!, e.message)
    }

    @Test
    fun `mapping params`() {
        call("network.mapping.add", buildJsonObject {
            put("urlPattern", "*/proto/order"); put("part", "request"); put("schema", "shop"); put("type", "fixture.v1.Order"); put("method", "POST")
        })
        assertEquals(BodyMappingSpec("*/proto/order", MappingPart.REQUEST, "shop", "fixture.v1.Order", method = "POST"), fake.lastMapping)
        assertEquals(ClientErrorCodes.NOT_FOUND, assertFailsWith<ClientException> { call("network.mapping.remove", buildJsonObject { put("id", "nope") }) }.code)
    }

    @Test
    fun `the query line goes through list and search, a bad one is refused (040)`() {
        call("network.list", buildJsonObject { put("q", "POST token"); put("status", "4xx") })
        assertEquals("POST token", fake.lastQuery!!.q)
        assertEquals("4xx", fake.lastQuery!!.filter!!.status)
        assertEquals(false, fake.lastQuery!!.allRows)
        call("network.list", buildJsonObject { put("q", "token"); put("allRows", true) })
        assertEquals(true, fake.lastQuery!!.allRows)
        call("network.search", buildJsonObject { put("q", "token"); put("limit", 5) })
        assertEquals(5, fake.searchQuery!!.limit)
        val bad = assertFailsWith<ClientException> { call("network.list", buildJsonObject { put("q", "stats:4xx") }) }
        assertEquals(ErrorCodes.INVALID_PARAMS, bad.code)
        assertTrue("did you mean status:" in bad.message!!, bad.message)
        assertFailsWith<ClientException> { call("network.search", buildJsonObject { put("limit", 5) }) }
    }

    @Test
    fun `saved filter operations (043)`() {
        assertEquals("-url:/health", (call("network.filters.list").result as JsonObject)["saved"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("status:2xx", (call("network.filters.add", buildJsonObject { put("words", "status:2xx") }).result as JsonObject)["saved"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals(ErrorCodes.INVALID_PARAMS, assertFailsWith<ClientException> { call("network.filters.add") }.code)
        call("network.filters.remove", buildJsonObject { put("word", "-url:/health") })
        assertEquals(ClientErrorCodes.NOT_FOUND, assertFailsWith<ClientException> { call("network.filters.remove", buildJsonObject { put("word", "x") }) }.code)
    }

    @Test
    fun `format rule params (039)`() {
        val added = call("network.format.add", buildJsonObject {
            put("urlPattern", "wss://x/*"); put("name", "orders"); put("pattern", "^(?<kind>\\w+)"); put("idPath", "h.rid"); put("direction", "in"); put("payloadFormat", "text")
        })
        assertEquals("f1", (added.result as kotlinx.serialization.json.JsonObject)["id"]!!.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        assertEquals(ErrorCodes.INVALID_PARAMS, assertFailsWith<ClientException> { call("network.format.add", buildJsonObject { put("urlPattern", "x"); put("direction", "up") }) }.code)
        assertEquals(ClientErrorCodes.NOT_FOUND, assertFailsWith<ClientException> { call("network.format.remove", buildJsonObject { put("id", "nope") }) }.code)
    }

    @Test
    fun `the timeline switch is read and set per app (056)`() {
        assertEquals("false", call("timeline.enabled").result.jsonObject["on"].toString())
        assertEquals("true", call("timeline.enabled", buildJsonObject { put("set", "on") }).result.jsonObject["on"].toString())
        assertTrue(fake.calls.contains("timelineEnabled com.example.shop true"), fake.calls.toString())
    }

    @Test
    fun `every catalog operation except the server's own has a handler`() {
        val serverOwned = setOf("daemon.status", "daemon.stop", "network.watch", "apps.watch", "timeline.watch", "layout.watch")
        assertEquals(Catalog.all.map { it.name }.toSet() - serverOwned, dispatcher.handled)
    }
}
