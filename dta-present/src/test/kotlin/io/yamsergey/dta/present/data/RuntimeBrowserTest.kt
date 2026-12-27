package io.yamsergey.dta.present.data

import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.ViewModelInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RuntimeBrowserTest {
    private val vm = ViewModelInfo(
        "v1", "app.CartViewModel", owner = "activity MainActivity",
        properties = listOf(
            PropertyInfo("state", "stateflow", "CartState", Json.parseToJsonElement("""{"items":2}"""), true),
            PropertyInfo("label", "field", "String", JsonPrimitive("x"), false),
        ),
        savedState = listOf(PropertyInfo("step", "savedstate", "Integer", JsonPrimitive(1), true)),
    )

    @Test
    fun `a ViewModel's properties and saved state are rows, values as JSON text`() {
        val rows = PropertyRows(vm)
        assertEquals(listOf("state", "label", "saved: step"), rows.rows.map { it.label })
        assertEquals("""{"items":2}""", rows.rows[0].value)
        assertEquals(listOf(true, false, true), rows.rows.map { it.editable })
    }

    @Test
    fun `an edit is the operation that makes it, refused when not JSON or read-only`() {
        val rows = PropertyRows(vm)
        assertEquals("runtime.vm.set" to mapOf("viewModel" to "v1", "path" to "state", "value" to """{"items":0}"""), rows.edit(0, """{"items":0}"""))
        assertEquals("runtime.saved.set" to mapOf("viewModel" to "v1", "key" to "step", "value" to "3"), rows.edit(2, "3"))
        assertEquals("a property value is JSON: a string in quotes (\"text\"), a number, true/false, null or an object", assertFailsWith<IllegalArgumentException> { rows.edit(0, "text") }.message)
        assertFailsWith<IllegalArgumentException> { rows.edit(1, "\"y\"") }
    }

    @Test
    fun `the table summarises a value in one line, cut at the room of its column`() {
        val rows = PropertyRows(vm)
        assertEquals("{1} items 2", rows.preview(0))
        assertEquals("\"x\"", rows.preview(1))
        assertEquals("{1} items 2", rows.summary(0, 100) { it.length })
        assertEquals("{1} it…", rows.summary(0, 7) { it.length })
        assertEquals("{1} items 2", rows.rows[0].preview)
    }

    @Test
    fun `the cell's tooltip is the pretty value, cut after 40 lines with the count`() {
        val short = PropertyRows(vm)
        assertEquals(short.pretty(0), short.tooltip(0))
        val big = PropertyRows(ViewModelInfo("v9", "app.BigViewModel", properties = listOf(PropertyInfo("items", "stateflow", "List", JsonArray((1..100).map { JsonPrimitive(it) }), false, name = "items"))))
        val lines = big.tooltip(0).lines()
        assertEquals(41, lines.size)
        assertEquals(big.pretty(0).lines().take(40), lines.take(40))
        assertEquals("… ${big.pretty(0).lines().size - 40} more lines — shown below", lines.last())
    }

    @Test
    fun `the viewer shows the value pretty, a header, and the whole ViewModel when nothing is chosen`() {
        val rows = PropertyRows(vm)
        assertEquals("{\n  \"items\": 2\n}", rows.pretty(0))
        assertEquals("\"x\"", rows.pretty(1))
        assertEquals("state · stateflow · CartState · editable", rows.header(0))
        assertEquals("label · field · String · read-only", rows.header(1))
        assertEquals("saved: step · savedstate · Integer · editable", rows.header(2))
        assertEquals("{\n  \"state\": {\n    \"items\": 2\n  },\n  \"label\": \"x\",\n  \"savedState\": {\n    \"step\": 1\n  }\n}", rows.whole())
        assertEquals(true, rows.structured(0))
        assertEquals(false, rows.structured(1))
    }

    @Test
    fun `a reference reads as an arrow to its class, read-only`() {
        val withRef = ViewModelInfo("v2", "app.ForecastViewModel", properties = listOf(
            PropertyInfo("repository", "reference", "ForecastRepository", JsonPrimitive("app.data.ForecastRepository"), false, "a reference"),
        ))
        val rows = PropertyRows(withRef)
        assertEquals("→ ForecastRepository", rows.rows[0].preview)
        assertEquals(false, rows.structured(0))
        assertEquals("repository · reference · ForecastRepository · read-only (a reference)", rows.header(0))
    }

    @Test
    fun `rows read a function by its kind or marked place, not by its text`() {
        val arrow = JsonPrimitive("→ function")
        val rows = PropertyRows(io.yamsergey.dta.protocol.data.ViewModelInfo("v1", "com.x.Vm", properties = listOf(
            io.yamsergey.dta.protocol.data.PropertyInfo("state", "stateflow", "State", kotlinx.serialization.json.JsonObject(mapOf("onPick" to arrow, "title" to arrow)), false, nonValues = listOf(listOf("onPick"))),
            io.yamsergey.dta.protocol.data.PropertyInfo("arrowText", "stateflow", "String", arrow, false),
            io.yamsergey.dta.protocol.data.PropertyInfo("callback", "reference", "function", arrow, false),
        )))
        assertEquals("{2} onPick → function · title \"→ function\"", rows.preview(0))
        assertEquals("\"→ function\"", rows.preview(1))
        assertEquals("\"→ function\"", rows.rows[1].preview)
        assertEquals(listOf(listOf("onPick")), rows.functions(0))
        assertEquals(emptyList(), rows.functions(1))
        assertEquals(listOf(emptyList()), rows.functions(2))
        assertEquals(listOf(listOf("state", "onPick"), listOf("callback")), rows.wholeFunctions())
    }

    @Test
    fun `the tooltip reads a function unquoted, a string quoted`() {
        val arrow = JsonPrimitive("→ function")
        val rows = PropertyRows(io.yamsergey.dta.protocol.data.ViewModelInfo("v1", "com.x.Vm", properties = listOf(
            io.yamsergey.dta.protocol.data.PropertyInfo("action", "stateflow", "Vm${'$'}Lambda0", arrow, false, nonValues = listOf(emptyList())),
            io.yamsergey.dta.protocol.data.PropertyInfo("arrowText", "stateflow", "String", arrow, false),
        )))
        assertEquals("→ function", rows.tooltip(0))
        assertEquals("\"→ function\"", rows.tooltip(1))
    }
}
