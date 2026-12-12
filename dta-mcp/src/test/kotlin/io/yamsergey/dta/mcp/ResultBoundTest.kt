package io.yamsergey.dta.mcp

import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 077 A3 (research R3): the agent server's bound is a safety net; every hit is recorded and states itself. */
class ResultBoundTest {
    private val lines = mutableListOf<String>()
    private val hits = BoundHits(log = { lines += it })

    private fun doc(text: String) = DtaJson.parseToJsonElement(text).jsonObject

    private fun blob(chars: Int) = Selected(null, buildJsonObject { put("blob", "x".repeat(chars)); put("kept", 1) })

    @Test
    fun `an unknown shape over the bound becomes tooLarge with bytes, bound and how, never a text fragment`() {
        val text = ResultBound(4_096, hits).apply("data.prefs.read", blob(100_000))
        assertTrue(text.toByteArray().size <= 4_096, "within the bound")
        val result = doc(text)["result"]!!.jsonObject
        assertTrue(result["tooLarge"] is JsonObject, "an object, not a string cut from the middle: $result")
        val tooLarge = result["tooLarge"]!!.jsonObject
        assertTrue(tooLarge["bytes"]!!.jsonPrimitive.content.toLong() > 100_000)
        assertEquals(4_096, tooLarge["bound"]!!.jsonPrimitive.content.toInt())
        assertTrue("output=<file>" in result["how"]!!.jsonPrimitive.content, result["how"].toString())
        assertTrue("x".repeat(100) !in text, "no fragment of the answer")
    }

    @Test
    fun `the tooLarge answer keeps the selection`() {
        val text = ResultBound(4_096, hits).apply("data.prefs.read", Selected(io.yamsergey.dta.protocol.ops.SelectionStatement("emulator-5554", io.yamsergey.dta.protocol.ops.DeviceRule.NAMED), blob(100_000).result))
        assertEquals("emulator-5554", doc(text)["selection"]!!.jsonObject["device"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a structural cut keeps its truncated statement and is recorded`() {
        val entries = JsonArray((1..400).map { buildJsonObject { put("id", "r:$it"); put("url", "https://example.com/" + "p".repeat(40)) } })
        val text = ResultBound(4_000, hits).apply("timeline.events", Selected(null, buildJsonObject { put("entries", entries) }))
        val d = doc(text)
        assertTrue(d["truncated"] != null, "the cut is stated")
        assertEquals(mapOf("timeline.events" to 1), hits.counts())
        assertEquals("structural", hits.records().single().kind)
    }

    @Test
    fun `an answer within the bound is not a hit`() {
        ResultBound(65_536, hits).apply("network.clear", Selected(null, buildJsonObject { put("cleared", 3) }))
        assertEquals(emptyMap(), hits.counts())
        assertTrue(lines.isEmpty())
    }

    @Test
    fun `a fallback is recorded with op, bytes, bound and kind, and a line goes to the log`() {
        ResultBound(4_096, hits).apply("data.prefs.read", blob(100_000))
        ResultBound(4_096, hits).apply("data.prefs.read", blob(100_000))
        assertEquals(mapOf("data.prefs.read" to 2), hits.counts())
        val r = hits.records().first()
        assertEquals("data.prefs.read", r.op)
        assertEquals(4_096, r.bound)
        assertTrue(r.bytes > 100_000)
        assertEquals("fallback", r.kind)
        assertEquals(2, lines.size)
        assertTrue("data.prefs.read" in lines[0] && "fallback" in lines[0] && "4096" in lines[0], lines[0])
    }

    @Test
    fun `DTA_MCP_MAX_BYTES sets the bound for both servers through one reader`() {
        assertEquals(2_048, ResultBound.fromEnv(mapOf("DTA_MCP_MAX_BYTES" to "2048"), hits).maxBytes)
        assertEquals(ResultBound.DEFAULT_MAX_BYTES, ResultBound.fromEnv(emptyMap(), hits).maxBytes)
        assertEquals(ResultBound.DEFAULT_MAX_BYTES, ResultBound.fromEnv(mapOf("DTA_MCP_MAX_BYTES" to "lots"), hits).maxBytes)
    }

    @Test
    fun `NoBoundHits fails a suite that had a hit and passes one that had none`() {
        NoBoundHits.verify(hits)
        ResultBound(4_096, hits).apply("data.prefs.read", blob(100_000))
        val e = assertFailsWith<AssertionError> { NoBoundHits.verify(hits) }
        assertTrue("data.prefs.read" in e.message!!, e.message)
        assertNull(runCatching { NoBoundHits.verify(BoundHits()) }.exceptionOrNull())
    }

    @Test
    fun `daemon_status carries boundHits from this server's counter`() {
        ResultBound(4_096, hits).apply("data.prefs.read", blob(100_000))
        val tools = McpTools(call = { _, _ -> Selected(null, buildJsonObject { put("version", "x") }) }, hits = hits)
        val text = kotlinx.coroutines.runBlocking { tools.invoke("daemon_status", JsonObject(emptyMap())) }.text
        val counts = doc(text)["result"]!!.jsonObject["boundHits"]!!.jsonObject
        assertEquals(1, counts["data.prefs.read"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `daemon_status says boundHits is empty when nothing was cut`() {
        val tools = McpTools(call = { _, _ -> Selected(null, buildJsonObject { put("version", "x") }) }, hits = hits)
        val text = kotlinx.coroutines.runBlocking { tools.invoke("daemon_status", JsonObject(emptyMap())) }.text
        assertEquals(JsonObject(emptyMap()), doc(text)["result"]!!.jsonObject["boundHits"])
    }
}
