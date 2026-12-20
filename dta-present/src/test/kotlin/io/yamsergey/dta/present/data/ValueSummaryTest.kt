package io.yamsergey.dta.present.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Feature 079 (D1): a value in one line for the Runtime table: fields in order, collections by count, cut with "…". */
class ValueSummaryTest {
    private val fixtures = listOf("weather-hilt", "weather-metro", "broker-koin", "channel-fixture", "plain-app")

    /** Every ViewModel value the fixtures answered, by where it came from. Masked leaves are strings: structure, keys and counts are real. */
    private val values: List<Pair<String, JsonElement>> = fixtures.flatMap { fx ->
        val dir = File(javaClass.getResource("/canned/079/$fx/viewmodels")!!.toURI())
        dir.listFiles { f -> f.name.endsWith(".json") }!!.sortedBy { it.name }.flatMap { f ->
            val result = Json.parseToJsonElement(f.readText()).jsonObject["result"]!!.jsonObject
            if (f.name == "list.json") result["viewModels"]!!.jsonArray.flatMap { vm ->
                vm.jsonObject["properties"]?.jsonArray.orEmpty().filter { it.jsonObject["kind"]?.let { k -> (k as JsonPrimitive).content } != "reference" }
                    .mapNotNull { p -> p.jsonObject["value"]?.let { "$fx/list/${(vm.jsonObject["className"] as JsonPrimitive).content.substringAfterLast('.')}.${(p.jsonObject["path"] as JsonPrimitive).content}" to it } }
            } else listOfNotNull(result["value"]?.let { "$fx/${f.name}" to it })
        }
    }

    private fun summary(v: JsonElement, room: Int = Int.MAX_VALUE, real: Int? = null) = ValueSummary.of(v, room, { it.length }, real)
    private fun json(s: String) = Json.parseToJsonElement(s)

    @Test
    fun `the fixtures give objects, lists, maps and scalars`() {
        assertTrue(values.size >= 30, "values: ${values.size}")
        assertTrue(values.any { it.second is JsonObject } && values.any { it.second is JsonArray } && values.any { it.second is JsonPrimitive })
    }

    @Test
    fun `an object reads its size, then its top-level fields in order`() {
        for ((name, v) in values.filter { it.second is JsonObject }) {
            val o = v as JsonObject
            val s = summary(v)
            assertTrue(s.startsWith("{${o.size}}"), "$name: $s")
            if (o.isEmpty()) { assertEquals("{0}", s); continue }
            var from = s.indexOf(' ')
            for ((k, value) in o) {
                val at = s.indexOf(" $k ", from - 1).takeIf { it >= 0 } ?: s.indexOf(" $k", from - 1)
                assertTrue(at >= 0, "$name: field $k after $from in $s")
                from = at + 1
                val want = when (value) {
                    is JsonObject -> "$k {${value.size}}"
                    is JsonArray -> "$k [${value.size}]"
                    is JsonPrimitive -> if (value.isString) "$k \"" else "$k ${value.content}"
                }
                assertTrue(want in s, "$name: '$want' in $s")
            }
            assertFalse('\n' in s)
        }
    }

    @Test
    fun `fields are separated by a dot and collections never open`() {
        val state = json("""{"error":null,"query":"osl","results":["a","b","c","d","e"],"searching":false}""")
        assertEquals("""{4} error null · query "osl" · results [5] · searching false""", summary(state))
        assertEquals("""{3} a {2} · b [0] · c {0}""", summary(json("""{"a":{"x":1,"y":[1,2,3]},"b":[],"c":{}}""")))
    }

    @Test
    fun `a top-level list reads its count and its first elements, a paged one its real size`() {
        for ((name, v) in values.filter { it.second is JsonArray }) {
            val a = v as JsonArray
            val s = summary(v)
            assertTrue(s.startsWith("[${a.size}]"), "$name: $s")
            if (a.isNotEmpty()) assertTrue(s.length > "[${a.size}]".length, "$name: $s")
            assertEquals("[500]", summary(v, real = 500).substringBefore(' '), name)
        }
        assertEquals("""[3] "a", "b", 7""", summary(json("""["a","b",7]""")))
        assertEquals("""[2] {2}, [1]""", summary(json("""[{"x":1,"y":2},[1]]""")))
        assertEquals("[0]", summary(json("[]")))
        assertEquals("""[40] 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11 …""", summary(JsonArray((0..39).map { JsonPrimitive(it) })))
        assertEquals("{500} a 1 · b 2", summary(json("""{"a":1,"b":2}"""), real = 500))
    }

    @Test
    fun `scalars read as the value, strings quoted and cut inside the quotes`() {
        assertEquals("\"osl\"", summary(JsonPrimitive("osl")))
        assertEquals("42", summary(JsonPrimitive(42)))
        assertEquals("true", summary(JsonPrimitive(true)))
        assertEquals("null", summary(json("null")))
        assertEquals("\"a\\nb \\\"q\\\"\"", summary(JsonPrimitive("a\nb \"q\"")))
        val long = summary(json("""{"text":"${"x".repeat(300)}"}"""))
        assertTrue(long.length < 120 && long.endsWith("…\""), long)
        for ((name, v) in values.filter { it.second is JsonPrimitive }) {
            val s = summary(v)
            assertTrue(s.startsWith("\"") && s.endsWith("\""), "$name: $s")
        }
    }

    @Test
    fun `a summary that does not fit is cut at the room with an ellipsis, never longer than the room`() {
        for ((name, v) in values) {
            val full = summary(v)
            for (room in listOf(0, 1, 5, 12, 40, 80, 150, full.length - 1, full.length, full.length + 50)) {
                val s = summary(v, room)
                if (full.length <= room) assertEquals(full, s, "$name at $room")
                else {
                    assertTrue(s.length <= maxOf(room, 1), "$name at $room: '$s'")
                    assertTrue(s.endsWith("…"), "$name at $room: '$s'")
                    assertTrue(full.startsWith(s.dropLast(1).trimEnd()), "$name at $room: '$s'")
                    if (room > 3) assertTrue(s.length > 1)
                }
            }
        }
    }

    @Test
    fun `room is measured, not counted`() {
        val wide = { s: String -> s.sumOf { if (it == 'W') 3 else 1 as Int } }
        val s = ValueSummary.of(json("""{"a":"WWWWWWWWWW","b":1}"""), 20, wide)
        assertTrue(wide(s) <= 20 && s.endsWith("…"), s)
    }

    @Test
    fun `many fields end with a dot and an ellipsis instead of a page of text`() {
        val o = JsonObject((1..100).associate { "f$it" to JsonPrimitive(it) })
        val s = summary(o)
        assertTrue(s.startsWith("{100} f1 1 · f2 2") && s.endsWith(" · …") && s.length < 400, s)
    }
}
