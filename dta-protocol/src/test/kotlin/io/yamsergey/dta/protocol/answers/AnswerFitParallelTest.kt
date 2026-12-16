package io.yamsergey.dta.protocol.answers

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
import kotlin.test.assertTrue

/** D-290: lists that show the same items two ways are cut together and read on from one cursor; a list is never cut to nothing when it is told to keep one. */
class AnswerFitParallelTest {
    private val pad = "x".repeat(120)

    private fun page() = buildJsonObject {
        put("offset", 200)
        put("total", 500)
        put("children", JsonArray((200 until 400).map { i -> buildJsonObject { put("name", "$i"); put("short", pad); put("part", "vm/products/$i") } }))
        put("value", JsonArray((200 until 400).map { i -> buildJsonObject { put("id", i); put("name", pad) } }))
    }

    private val spec = AnswerFit.Spec(
        listOf("children", "value"), "a smaller limit", cursorParam = "offset", parallel = true,
        cursor = { a, _, kept -> ((a["offset"] as JsonPrimitive).content.toLong() + kept.size).toString() },
        beyond = { a -> mapOf("children" to ((a["total"] as JsonPrimitive).content.toInt() - 200 - 200)) },
    )

    @Test
    fun `two lists of one page are cut to the same length and say it once, with one cursor`() {
        val fitted = AnswerFit.fit("runtime.viewmodel", page(), spec)
        val kept = fitted["children"]!!.jsonArray.size
        assertEquals(kept, fitted["value"]!!.jsonArray.size, "the same items, shown both ways")
        assertTrue(kept in 1..199, "cut to what fits: $kept")
        val omitted = fitted["omitted"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, omitted.size, "one reason, one entry: $omitted")
        assertEquals("${200 + kept}", omitted.single()["next"]!!.jsonPrimitive.content)
        assertEquals(500 - 200 - kept, omitted.single()["count"]!!.jsonPrimitive.content.toInt(), "everything after what is shown, the page's own rest included")
        assertTrue("offset=${200 + kept}" in fitted["how"]!!.jsonPrimitive.content && "offset=400" !in fitted["how"]!!.jsonPrimitive.content, fitted["how"].toString())
    }

    @Test
    fun `a list that is told to keep one item keeps it even when that item alone is over the budget`() {
        val big = buildJsonObject { put("viewModels", JsonArray((1..5).map { buildJsonObject { put("id", "v$it"); put("blob", "y".repeat(40_000)) } })) }
        val keepOne = AnswerFit.Spec(listOf("viewModels"), "open one with runtime.viewmodel", keepFirst = true)
        val fitted = AnswerFit.fit("runtime.viewmodels", big, keepOne)
        assertEquals(1, fitted["viewModels"]!!.jsonArray.size, "an answer makes progress: the first one stays")
        assertEquals(4, fitted["omitted"]!!.jsonArray.single().jsonObject["count"]!!.jsonPrimitive.content.toInt())
        // Without the flag, none stays (as before).
        assertEquals(0, AnswerFit.fit("runtime.viewmodels", big, AnswerFit.Spec(listOf("viewModels")))["viewModels"]!!.jsonArray.size)
    }

    /** D-296: a page that stopped at its limit and is then cut for the budget reads on from the cut's cursor (it reaches the same rest), in both statements. */
    @Test
    fun `a stop at the limit and a cut for the budget give one cursor, the cut's`() {
        val entries = JsonArray((1..400).map { i -> buildJsonObject { put("id", "r1:$i"); put("pad", "x".repeat(200)) } })
        val answer = buildJsonObject {
            put("entries", entries); put("next", "r1:400")
            put("omitted", JsonArray(listOf(buildJsonObject { put("kind", "more"); put("next", "r1:400"); put("list", "entries") })))
            put("how", "the search stopped at its limit; call again with before=r1:400 to read on")
        }
        val fitted = AnswerFit.fit("network.search", answer, AnswerFit.networkPage())
        val kept = (fitted["entries"] as JsonArray).size
        assertTrue(kept < 400, "the page was cut for the budget")
        val cursor = (fitted["next"] as JsonPrimitive).content
        assertEquals("r1:$kept", cursor)
        val omitted = (fitted["omitted"] as JsonArray).map { it as JsonObject }
        assertTrue(omitted.all { (it["next"] as? JsonPrimitive)?.content == cursor || it["next"] == null }, "every entry reads on from the cut's cursor: $omitted")
        assertTrue("before=r1:400" !in (fitted["how"] as JsonPrimitive).content, "no stale cursor in the how: ${fitted["how"]}")
    }
}
