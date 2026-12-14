package io.yamsergey.dta.daemon.answers

import io.yamsergey.dta.protocol.answers.AnswerFit

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-219: a wide heap comparison (comparison.rows) is cut to the overview budget and says what it left out, not left to the server bound. */
class NestedListTest {
    private val wide = buildJsonObject {
        put("comparison", buildJsonObject {
            put("a", "empty"); put("b", "snap")
            put("rows", JsonArray((1..5000).map { i -> buildJsonObject { put("className", "app.Class$i"); put("bytesB", 100_000 - i) } }))
        })
        put("leftOut", "none")
    }

    @Test
    fun `a nested list is cut to the budget with omitted and how, and put back inside its object`() {
        val spec = AnswerFit.Spec(listOf("rows"), "top, package or origin")
        val fitted = NestedList.lower(AnswerFit.fit("runtime.heap.compare", NestedList.lift(wide, "comparison", "rows"), spec), "comparison", "rows")
        val comparison = fitted["comparison"]!!.jsonObject
        val rows = comparison["rows"]!!.jsonArray
        assertTrue(rows.size in 1 until 5000, "${rows.size}")
        assertEquals("app.Class1", (rows.first().jsonObject["className"] as JsonPrimitive).content, "the leading rows stay")
        assertEquals("snap", (comparison["b"] as JsonPrimitive).content)
        assertTrue(fitted["omitted"]!!.jsonArray.isNotEmpty())
        val how = (fitted["how"] as JsonPrimitive).content
        assertTrue("top" in how && "output" in how, how)
        assertTrue(fitted.toString().toByteArray().size <= AnswerFit.BUDGET + 2048)
    }

    @Test
    fun `an answer without the list is left alone`() {
        val small = JsonObject(mapOf("x" to JsonPrimitive(1)))
        assertEquals(small, NestedList.lower(NestedList.lift(small, "comparison", "rows"), "comparison", "rows"))
    }
}
