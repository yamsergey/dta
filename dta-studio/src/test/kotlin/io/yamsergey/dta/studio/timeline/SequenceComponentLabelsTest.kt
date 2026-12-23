package io.yamsergey.dta.studio.timeline

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.present.timeline.SequenceView
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.timeline.SequencePage
import io.yamsergey.dta.protocol.timeline.SequenceStep
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.awt.Font
import java.awt.event.MouseEvent
import java.io.File

/**
 * Feature 079 (B3): the Sequence draws the labels of SequenceLabels at 900 and 420 px: every arrow's words fit its span,
 * a query is only cut after the path was, and a row's hover gives the full URL (per arrow, not per diagram).
 * Inputs: every fixture's recorded sequence joined with its Network entries.
 */
class SequenceComponentLabelsTest : BasePlatformTestCase() {
    private val fixtures = listOf("weather-hilt", "weather-metro", "broker-koin", "channel-fixture", "plain-app")

    private fun result(fx: String, name: String) = Json.parseToJsonElement(File(javaClass.getResource("/canned/079/$fx/$name")!!.toURI()).readText()).jsonObject["result"]!!.jsonObject
    private fun str(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
    private fun num(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.longOrNull

    private fun page(fx: String): SequencePage {
        val page = DtaJson.decodeFromJsonElement(SequencePage.serializer(), result(fx, "timeline-sequence.json"))
        val entries = (result(fx, "network-list.json")["entries"] as JsonArray).map { it.jsonObject }.filter { str(it, "type") == "http" }.associateBy { str(it, "id")!! }
        return page.copy(steps = page.steps.map { s ->
            val e = s.takeIf { it.eventId != null }?.entryId?.let(entries::get) ?: return@map s
            val rest = str(e, "url")!!.substringAfter("://").let { "/" + it.substringAfter('/', "") }
            s.copy(
                method = str(e, "method"), path = rest.substringBefore('?'), query = rest.substringAfter('?', "").takeIf { it.isNotEmpty() }, url = str(e, "url"),
                status = if (s.back) num(e, "status")?.toInt() else null, durationMs = if (s.back) num(e, "durationMs") else null, atMs = if (s.back) num(e, "timeMs") else null,
            )
        })
    }

    private fun component(fx: String, width: Int): SequenceComponent {
        val c = SequenceComponent(onOpen = {})
        c.show(SequenceView(page = page(fx)), "")
        c.setSize(width, 2000)
        return c
    }

    private fun check(width: Int) {
        for (fx in fixtures) {
            val c = component(fx, width)
            val fm = c.getFontMetrics(Font(Font.MONOSPACED, Font.PLAIN, com.intellij.util.ui.JBUI.Fonts.label().size))
            val rows = c.items().filterIsInstance<io.yamsergey.dta.present.timeline.SequenceItem.Row>().map { it.step }
            var network = 0
            for (s in rows) {
                val text = c.arrowText(s, fm) ?: continue
                val span = kotlin.math.abs(c.laneX(s.to!!) - c.laneX(s.from))
                assertTrue("$fx @$width '$text' is ${fm.stringWidth(text)} px in a $span px span", fm.stringWidth(text) <= span)
                if (s.url != null) {
                    network++
                    val q = s.query
                    if (q != null && !s.back && "?$q" !in text) assertTrue("$fx @$width query cut before the path was an ellipsis alone: $text", text.contains(" …?") || text.endsWith("…"))
                }
            }
            assertTrue("$fx has arrows", rows.any { it.to != null })
            if (fx == "weather-hilt") assertTrue("network rows labelled: $network", network > 5)
        }
    }

    /**
     * T1: at 420 and 900 two responses to the same path that differ in query read differently; so do those that differ in
     * request time only, at 900 and wherever the time is the distinguisher (no other query to the path). At 420 the time
     * of a reply with a query goes before the query is cut (FR-002, user decision 2026-12-23).
     */
    private fun distinct(width: Int) {
        for (fx in fixtures) {
            val c = component(fx, width)
            val fm = c.getFontMetrics(Font(Font.MONOSPACED, Font.PLAIN, com.intellij.util.ui.JBUI.Fonts.label().size))
            val responses = c.items().filterIsInstance<io.yamsergey.dta.present.timeline.SequenceItem.Row>().map { it.step }.filter { it.back && it.url != null }
            for ((key, group) in responses.groupBy { it.method to it.path }.filterValues { it.size > 1 }) {
                val told = group.associateWith { c.arrowText(it, fm)!! }
                for ((a, b) in group.flatMap { x -> group.filter { y -> y !== x && (x.query != y.query || (x.atMs != y.atMs && (width >= 900 || group.all { z -> z.query == x.query }))) }.map { x to it } }) {
                    assertTrue("$fx @$width $key: '${told[a]}' and '${told[b]}' read alike", told[a] != told[b])
                }
            }
        }
    }

    fun testResponsesToTheSamePathAreToldApartAt420() = distinct(420)

    fun testResponsesToTheSamePathAreToldApartAt900() = distinct(900)

    /** T2: a note (content changed, window, toast) stays inside its lane at any width. */
    fun testNotesStayInsideTheirLane() {
        for (width in listOf(420, 900)) for (fx in fixtures) {
            val c = component(fx, width)
            val fm = c.getFontMetrics(Font(Font.MONOSPACED, Font.PLAIN, com.intellij.util.ui.JBUI.Fonts.label().size))
            val notes = c.items().filterIsInstance<io.yamsergey.dta.present.timeline.SequenceItem.Row>().map { it.step }.filter { it.to == null && !it.boundary }
            val rooms = io.yamsergey.dta.present.timeline.LaneTitles.of(c.lanes().map { it.id }, width) { c.laneX(it) }
            for (s in notes) {
                val (text, x, w) = c.noteBox(s, fm)
                val room = rooms.first { it.id == s.from }
                assertTrue("$fx @$width '$text' at $x+$w leaves its lane ${room.from}..${room.to}", x >= maxOf(room.from, c.laneX(io.yamsergey.dta.protocol.timeline.SequenceLanes.USER).coerceAtMost(0)) && x + w <= room.to + 1)
            }
        }
    }

    fun testLabelsFitAt900() = check(900)

    fun testLabelsFitAt420() = check(420)

    fun testHoverIsPerArrowWithTheFullUrl() {
        val c = component("weather-hilt", 900)
        val items = c.items().filterIsInstance<io.yamsergey.dta.present.timeline.SequenceItem.Row>()
        val index = c.items().indexOf(items.first { it.step.url != null && !it.step.back })
        val step = items.first { it.step.url != null && !it.step.back }.step
        val tip = c.getToolTipText(MouseEvent(c, 0, 0, 0, 10, index * c.rowBounds(0).height + 3, 0, false))!!
        assertTrue(tip, tip.removePrefix("<html>").startsWith(step.url!! + "<br>"))
        val other = c.items().indexOf(items.first { it.step.url != null && it.step.url != step.url })
        val tip2 = c.getToolTipText(MouseEvent(c, 0, 0, 0, 10, other * c.rowBounds(0).height + 3, 0, false))!!
        assertFalse("another arrow, another hover: $tip2 vs $tip", tip2.removePrefix("<html>").startsWith(step.url!! + "<br>"))
    }
}
