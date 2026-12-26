package io.yamsergey.dta.sidecar.ui.json

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Graph cards: the text stays inside the card, and Expand all / Collapse all fit the graph at once. */
class CardTextTest {
    private val measure: (String) -> Int = { it.length * 10 }

    @Test
    fun `a row that fits is as it is`() {
        val r = CardText.row("id: ", "7", CardText.CLOSED, 200, measure)
        assertEquals("id: " to "7 ▸", r.key to r.value)
    }

    @Test
    fun `a long value is cut and keeps its arrow`() {
        val r = CardText.row("loader: ", "x".repeat(80), CardText.CLOSED, 200, measure)
        assertEquals("loader: ", r.key)
        assertTrue(r.value.endsWith("… ▸"), r.value)
        assertTrue(measure(r.key + r.value) <= 200, r.key + r.value)
    }

    @Test
    fun `a long key and a long value both stay inside`() {
        val r = CardText.row("k".repeat(80) + ": ", "v".repeat(80), "", 200, measure)
        assertTrue(measure(r.key + r.value) <= 200, r.key + r.value)
        assertTrue(r.value.length > 3, "the value is still shown")
    }

    private val view = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/json/JsonGraphView.kt").readText()

    @Test
    fun `expand all and collapse all fit at once`() {
        for (name in listOf("expandAll", "collapseAll")) {
            val body = view.substringAfter("fun $name() {").substringBefore("\n    }")
            assertTrue("refit()" in body, "$name: $body")
        }
    }

    @Test
    fun `a card is clipped and its texts are cut to its width`() {
        val card = view.substringAfter("fun drawCard(")
        assertTrue("canvas.clipRect(box)" in card)
        assertTrue("CardText.row(" in card)
        assertTrue("ValueSummary.cut(c.title" in card)
    }

    @Test
    fun `a ViewModel's cards are laid out with the graph's own font, not a guessed width`() {
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/vm/StateScreen.kt").readText()
        assertTrue("measure = io.yamsergey.dta.sidecar.ui.json.GraphText.measure()" in screen)
    }
}
