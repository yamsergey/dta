package io.yamsergey.dta.present.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Feature 079 (E1): column widths of the Data tables: content up to a cap, the widest column takes the rest, no shrink. */
class ColumnWidthsTest {
    private val fixtures = listOf("weather-hilt", "weather-metro", "broker-koin", "channel-fixture", "plain-app")
    private class Table(val name: String, val headers: List<String>, val rows: List<List<String>>)

    private fun result(f: File) = Json.parseToJsonElement(f.readText()).jsonObject["result"]!!.jsonObject

    /** Every table of the fixtures as the Data tab shows it: query pages as DataText shows their cells, preferences as Key / Type / Value. */
    private val tables: List<Table> = fixtures.flatMap { fx ->
        val dir = File(javaClass.getResource("/canned/079/$fx/data")!!.toURI())
        dir.listFiles()!!.sortedBy { it.name }.mapNotNull { f ->
            when {
                f.name.endsWith(".rows.json") -> {
                    val r = result(f)
                    Table("$fx/${f.name}", r["columns"]!!.jsonArray.map { (it as JsonPrimitive).content },
                        r["rows"]!!.jsonArray.map { row -> row.jsonArray.map { DataText.cell(io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.data.Cell.serializer(), it)) } })
                }
                f.name.endsWith(".prefs.json") -> {
                    val r = result(f)
                    Table("$fx/${f.name}", listOf("Key", "Type", "Value"), r["entries"]!!.jsonArray.map { e ->
                        val o = e.jsonObject
                        listOf((o["key"] as JsonPrimitive).content, (o["type"] as JsonPrimitive).content, (o["value"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: o["value"].toString())
                    })
                }
                else -> null
            }
        }
    }

    private val measure = { s: String -> s.length * 8 + 16 }
    private val min = 60
    private val cap = 360
    private fun fit(t: Table, viewport: Int) = ColumnWidths.fit(t.headers, t.rows, measure, min, cap, viewport)
    /** The widest cell of the column, not its header: who takes the spare room. */
    private fun content(t: Table, c: Int) = t.rows.take(200).maxOfOrNull { measure(it[c]) } ?: measure(t.headers[c])
    private fun natural(t: Table, c: Int) = (listOf(measure(t.headers[c])) + t.rows.take(200).map { measure(it[c]) }).max()

    @Test
    fun `the fixtures give tables of every shape`() {
        assertTrue(tables.size >= 14, "tables: ${tables.size}")
        assertTrue(tables.any { it.rows.isEmpty() } || tables.any { it.rows.isNotEmpty() })
        assertTrue(tables.any { t -> t.headers.size >= 4 })
    }

    @Test
    fun `each column is as wide as its header or content, within the minimum and the cap`() {
        for (t in tables) {
            val w = fit(t, 0)
            assertEquals(t.headers.size, w.size, t.name)
            for (c in t.headers.indices) assertEquals(natural(t, c).coerceIn(min, cap), w[c], "${t.name} col $c")
        }
    }

    @Test
    fun `a wide window gives the rest to the widest-content column, a narrow one shrinks nothing`() {
        for (t in tables) for (viewport in listOf(300, 900, 1600, 5000)) {
            val base = t.headers.indices.map { natural(t, it).coerceIn(min, cap) }
            val w = fit(t, viewport)
            if (base.sum() >= viewport) assertEquals(base, w, "${t.name} at $viewport")
            else {
                assertEquals(viewport, w.sum(), "${t.name} at $viewport")
                val widest = t.headers.indices.maxByOrNull { content(t, it) }!!
                assertEquals(base.mapIndexed { i, b -> if (i == widest) viewport - (base.sum() - b) else b }, w, "${t.name} at $viewport")
            }
        }
    }

    @Test
    fun `rows beyond the 200th do not count`() {
        val rows = (1..300).map { listOf(if (it > 200) "x".repeat(40) else "a") }
        assertEquals(listOf(60), ColumnWidths.fit(listOf("c"), rows, measure, min, cap, 0))
        assertEquals(listOf(measure("x".repeat(40)).coerceAtMost(cap)), ColumnWidths.fit(listOf("c"), rows.takeLast(100), measure, min, cap, 0))
    }

    @Test
    fun `hand-built tables`() {
        assertEquals(emptyList(), ColumnWidths.fit(emptyList(), emptyList(), measure, min, cap, 900))
        assertEquals(listOf(measure("identifier"), min), ColumnWidths.fit(listOf("identifier", "n"), listOf(listOf("1", "2")), measure, min, cap, 0))
        assertEquals(listOf(cap), ColumnWidths.fit(listOf("c"), listOf(listOf("y".repeat(500))), measure, min, cap, 0))
        // the extra goes to the widest column
        assertEquals(listOf(130, 60 + 0), ColumnWidths.fit(listOf("aaaaaaaaaaaaa", "b"), listOf(listOf("a", "b")), measure, min, cap, 190))
        assertEquals(listOf(measure("aaaaaaaaaaaaa"), min), ColumnWidths.fit(listOf("aaaaaaaaaaaaa", "b"), emptyList(), measure, min, cap, 0))
        // the filler may pass the cap
        assertEquals(listOf(1000), ColumnWidths.fit(listOf("c"), listOf(listOf("y".repeat(500))), measure, min, cap, 1000))
    }

    @Test
    fun `a width the window has not given yet leaves the columns as they are`() {
        for (t in tables) assertEquals(fit(t, 0), fit(t, -1), t.name)
    }

    @Test
    fun `the spare room goes to the column whose cells are widest, not to the one with the longest header or type`() {
        val headers = listOf("identifier_long_header", "Type", "Value")
        val rows = listOf(listOf("1", "boolean", "false"), listOf("2", "stringSet", "[\"a\",\"b\",\"c\",\"d\",\"e\"]"))
        val w = ColumnWidths.fit(headers, rows, measure, min, cap, 900)
        assertEquals(900, w.sum())
        assertEquals(w.max(), w[2], w.toString())
        // Cells wider than the cap on two columns: the wider one fills (the first of equals only when they are equal).
        val two = ColumnWidths.fit(listOf("a", "b"), listOf(listOf("x".repeat(60), "y".repeat(90))), measure, min, cap, 1000)
        assertEquals(listOf(cap, 1000 - cap), two)
        assertEquals(listOf(1000 - cap, cap), ColumnWidths.fit(listOf("a", "b"), listOf(listOf("x".repeat(60), "y".repeat(60))), measure, min, cap, 1000))
    }

    @Test
    fun `in a narrow window the yielding column gives way so the next and some of the rest show`() {
        fun fit(viewport: Int) = ColumnWidths.fit(listOf("Property", "Kind", "Value"), listOf(listOf("p".repeat(199), "k".repeat(70), "v".repeat(300))), { it.length }, 60, 360, viewport, rest = 2, yields = 0)
        assertEquals(listOf(110, 70, 60), fit(240))
        assertEquals(listOf(199, 70, 131), fit(400))
        // Never under the minimum: below that the table scrolls.
        assertEquals(listOf(60, 70, 60), fit(150))
    }
}
