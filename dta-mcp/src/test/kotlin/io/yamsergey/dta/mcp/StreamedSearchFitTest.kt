package io.yamsergey.dta.mcp

import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** D-268 (077 FR-008 as amended by D-237): the streamed search's gathered page is fitted for the agent, never cut by the bound. */
class StreamedSearchFitTest {
    private val rows = (1..700).map { i ->
        buildJsonObject { put("id", "e$i"); put("timeMs", i.toLong()); put("hits", buildJsonObject { put("url", "https://example.test/echo/$i?q=" + "x".repeat(60)) }) }
    }
    private val page = JsonObject(mapOf("entries" to JsonArray(rows)))

    private fun answer(form: String?): JsonObject {
        val tools = McpTools(call = { _, _ -> error("the plain call is not used") }, find = { _, _ -> Selected(null, page) })
        val params = buildJsonObject { put("q", "echo"); form?.let { put("form", it) } }
        val out = runBlocking { tools.invoke("network_search", params) }
        assertFalse(out.isError, out.text)
        assertTrue(out.text.toByteArray().size <= ResultBound.DEFAULT_MAX_BYTES, "${out.text.length} bytes")
        assertFalse("\"truncated\"" in out.text, "cut by the bound: ${out.text.take(300)}")
        return DtaJson.parseToJsonElement(out.text.substringBefore("\n\n")).jsonObject["result"]!!.jsonObject
    }

    @Test
    fun `a search over the budget is the leading entries with omitted items, a cursor and how, concise and detailed`() {
        for (form in listOf(null, "detailed")) {
            val r = answer(form)
            val shown = r["entries"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
            assertTrue(shown.isNotEmpty() && shown.size < 700, "$form: ${shown.size}")
            assertEquals(rows.take(shown.size).map { it["id"]!!.jsonPrimitive.content }, shown, "the leading entries, in order")
            val item = r["omitted"]!!.jsonArray.map { it.jsonObject }.single { it["kind"]!!.jsonPrimitive.content == "items" }
            assertEquals(700 - shown.size, item["count"]!!.jsonPrimitive.content.toInt())
            assertEquals(shown.last(), item["next"]!!.jsonPrimitive.content, "the cursor is the last entry shown")
            assertTrue("before=" in r["how"]!!.jsonPrimitive.content, r["how"].toString())
        }
    }
}
