package io.yamsergey.dta.sidecar.ui.rules

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** A rule that keeps being hit must still take a long press and a tap: its row is not built again for a new count. */
class RulesRowsKeptTest {
    private fun row(hits: Long, enabled: Boolean = true, title: String = "Delay messages", where: String = "/live", degraded: List<String> = emptyList()) =
        RulesModel.Row("a1", null, title, "$where · $hits hits", enabled, hits, degraded)

    @Test
    fun `a new hit count leaves the rows as they are`() {
        assertEquals(rulesShape(listOf(row(1)), readOnly = false), rulesShape(listOf(row(2)), readOnly = false))
    }

    @Test
    fun `anything else a row shows or does builds them again`() {
        val now = rulesShape(listOf(row(1)), readOnly = false)
        for (other in listOf(row(1, enabled = false), row(1, title = "Delay"), row(1, where = "/other"), row(1, degraded = listOf("not applied"))))
            assertNotEquals(now, rulesShape(listOf(other), readOnly = false))
        assertNotEquals(now, rulesShape(listOf(row(1)), readOnly = true))
        assertNotEquals(now, rulesShape(emptyList(), readOnly = false))
    }

    @Test
    fun `the screen draws by that, and asks about the row as it is now`() {
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/rules/RulesScreen.kt").readText()
        val render = screen.substringAfter("fun render()").substringBefore("private fun change")
        assertTrue(render.indexOf("rulesShape(s.rows, readOnly)") in 0 until render.indexOf("list.removeAllViews()"), render)
        assertTrue("if (shape == drawn)" in render)
        assertTrue("rules.state.rows.firstOrNull { it.id == row.id }" in render)
    }
}
