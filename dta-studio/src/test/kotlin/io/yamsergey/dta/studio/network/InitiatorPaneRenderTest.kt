package io.yamsergey.dta.studio.network

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTabbedPane
import io.yamsergey.dta.present.network.EntryDetail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Feature 079 (C2): the Initiator tab at the default Network splitter of a 900 px window (0.68: the detail is about 290 px)
 * and narrow. The app frame's name and `File:line` stay whole or say so on hover; the link sits under the name when the two
 * do not fit on a line and beside it when they do. Pictures go to build/body-views/.
 */
class InitiatorPaneRenderTest : BasePlatformTestCase() {
    private val out = File("build/body-views").apply { mkdirs() }
    private val scope = CoroutineScope(Dispatchers.Default)
    private val fixtures = listOf("weather-hilt", "weather-metro", "broker-koin", "channel-fixture", "plain-app")

    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())

    private fun layout(c: Component) {
        c.doLayout()
        (c as? Container)?.components?.forEach(::layout)
    }

    /** Every canned entry with an initiator: (name, result). */
    private val entries: List<Pair<String, JsonObject>> = fixtures.flatMap { fx ->
        val dir = File(javaClass.getResource("/canned/079/$fx/network-entries")!!.toURI())
        dir.listFiles { f -> f.name.endsWith(".json") }!!.sortedBy { it.name }.mapNotNull { f ->
            val result = Json.parseToJsonElement(f.readText()).jsonObject["result"] as JsonObject
            ("$fx/${f.name}" to result).takeIf { EntryDetail.of(result).initiator != null }
        }
    }

    private fun initiatorAt(result: JsonObject, width: Int, name: String): InitiatorPage {
        val pane = EntryDetailPane(project, scope)
        pane.showLoaded("r1-1:1", result)
        val tabs = all(pane).filterIsInstance<JBTabbedPane>().single()
        tabs.selectedIndex = (0 until tabs.tabCount).first { tabs.getTitleAt(it) == "Initiator" }
        pane.setSize(width, 700)
        repeat(4) { layout(pane) }
        val page = all(pane).filterIsInstance<InitiatorPage>().single()
        val image = BufferedImage(width, 700, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try { pane.paint(g) } finally { g.dispose() }
        ImageIO.write(image, "png", File(out, "initiator-${name.replace('/', '-')}-$width.png"))
        return page
    }

    fun `test the first app frame is whole at the default splitter and narrow`() {
        assertTrue(entries.size >= 40)
        for (width in listOf(290, 420, 640)) for ((name, result) in entries) {
            val page = initiatorAt(result, width, name)
            val rows = page.appRows()
            val first = rows.firstOrNull { it.first } ?: continue
            val where = "$name at $width"
            // The name reads whole (not cut) or its tooltip has the whole frame; the link is never cut.
            if (!first.nameWhole()) assertEquals(where, first.frame.text, first.nameLabel.toolTipText)
            first.linkLabel?.let { link ->
                assertTrue("$where: link '${link.text}' cut: ${link.width} < ${link.preferredSize.width}", link.width >= link.preferredSize.width)
                // Too long for the pane: cut in the middle with the line number kept, the whole frame on hover.
                if (first.linkFullWidth > link.width) {
                    assertTrue("$where: '${link.text}'", link.text.contains("…") && link.text.matches(Regex(".*:\\d+$")))
                    assertTrue(link.toolTipText.contains(first.frame.text.substringAfterLast('(')))
                }
            }
            // Under the name when the two do not fit on a line, beside it when they do.
            if (first.linkLabel != null) {
                val fits = first.nameFullWidth + first.gap + first.linkFullWidth <= first.width
                assertEquals("$where: ${first.nameLabel.text}", !fits, first.linkLabel!!.y > first.nameLabel.y)
            }
        }
    }

    fun `test every app row reads whole or says so, and a wide pane puts the link beside the name`() {
        for ((name, result) in entries) {
            val narrow = initiatorAt(result, 290, name)
            for (row in narrow.appRows()) {
                assertEquals("$name: ${row.frame.text}", row.frame.text, row.nameLabel.toolTipText)
                assertFalse(row.nameLabel.text.contains("\$lambda"))
            }
            val wide = initiatorAt(result, 900, name)
            for (row in wide.appRows().filter { it.linkLabel != null && it.nameFullWidth + it.gap + it.linkFullWidth <= it.width }) {
                assertEquals("$name: ${row.nameLabel.text}", row.nameLabel.y, row.linkLabel!!.y)
                assertTrue(row.linkLabel!!.x > row.nameLabel.x)
            }
        }
    }

    fun `test folded runs are one line with the count and show all lists every frame`() {
        val (name, result) = entries.first { (_, r) -> EntryDetail.of(r).initiator!!.frames.size > 40 && EntryDetail.of(r).initiator!!.frames.any { it.app } }
        val page = initiatorAt(result, 290, name)
        val folds = page.foldLabels()
        assertTrue(folds.isNotEmpty())
        assertTrue(folds.all { Regex("""^▸ \d+ (library|generated) frames?( · .+)?$""").matches(it.text) })
        val before = page.appRows().size
        page.toggleShowAll()
        repeat(4) { layout(page) }
        assertTrue(page.foldLabels().isEmpty())
        assertEquals(EntryDetail.of(result).initiator!!.frames.size, page.frameLines())
        assertEquals(before, page.appRows().size)
        page.toggleShowAll()
        assertEquals(folds.map { it.text }, page.foldLabels().map { it.text })
    }

    fun `test a clicked fold opens its frames in place`() {
        val (name, result) = entries.first { (_, r) -> EntryDetail.of(r).initiator!!.frames.size > 40 }
        val page = initiatorAt(result, 290, name)
        val folds = page.foldLabels()
        val total = page.frameLines()
        page.openFold(0)
        assertEquals(folds.size - 1, page.foldLabels().size)
        assertTrue(page.frameLines() > total)
    }

    fun `test the truncated stack says how many frames were not captured`() {
        val (name, result) = entries.first { (_, r) -> EntryDetail.of(r).initiator!!.truncated != null }
        val page = initiatorAt(result, 290, name)
        assertTrue(page.texts().any { it.endsWith("more frames not captured") })
    }

    fun `test Show all and an opened fold stay while the same entry is read again, another entry starts closed`() {
        val (name, result) = entries.first { (_, r) -> EntryDetail.of(r).initiator!!.frames.size > 40 }
        val pane = EntryDetailPane(project, scope)
        fun page(id: String): InitiatorPage {
            pane.showLoaded(id, result)
            val tabs = all(pane).filterIsInstance<JBTabbedPane>().single()
            tabs.selectedIndex = (0 until tabs.tabCount).first { tabs.getTitleAt(it) == "Initiator" }
            pane.setSize(290, 700)
            repeat(3) { layout(pane) }
            return all(pane).filterIsInstance<InitiatorPage>().single()
        }
        val first = page("r1-1:1")
        val folds = first.foldLabels().size
        first.openFold(0)
        assertEquals(name, folds - 1, page("r1-1:1").foldLabels().size)
        page("r1-1:1").toggleShowAll()
        assertTrue(page("r1-1:1").foldLabels().isEmpty())
        assertEquals(folds, page("r1-1:2").foldLabels().size)
        // D-327: back to the first entry (:1, then :2, then :1): its Show all is still on, and :2 still has its own state.
        assertTrue("an entry selected again keeps its Show all", page("r1-1:1").foldLabels().isEmpty())
        page("r1-1:2").toggleShowAll()
        assertTrue(page("r1-1:1").foldLabels().isEmpty())
        assertTrue(page("r1-1:2").foldLabels().isEmpty())
        assertEquals(folds, page("r1-1:3").foldLabels().size)
    }

    fun `test the states kept are bounded`() {
        val (_, result) = entries.first { (_, r) -> EntryDetail.of(r).initiator!!.frames.size > 40 }
        val pane = EntryDetailPane(project, scope)
        fun page(id: String): InitiatorPage {
            pane.showLoaded(id, result)
            val tabs = all(pane).filterIsInstance<JBTabbedPane>().single()
            tabs.selectedIndex = (0 until tabs.tabCount).first { tabs.getTitleAt(it) == "Initiator" }
            pane.setSize(290, 700)
            repeat(3) { layout(pane) }
            return all(pane).filterIsInstance<InitiatorPage>().single()
        }
        page("e0").toggleShowAll()
        for (i in 1..100) page("e$i")
        assertTrue("the oldest is forgotten, memory stays bounded", page("e0").foldLabels().isNotEmpty())
    }

    /** V1: the method of a frame is never cut: the class shrinks, then the name wraps. */
    fun `test the method of every app frame is whole at 290 and 900 px, the class shrinks or the name wraps`() {
        var shrunk = 0
        for (width in listOf(290, 420, 900)) for ((name, result) in entries) {
            for (row in initiatorAt(result, width, name).appRows()) {
                val full = io.yamsergey.dta.present.network.InitiatorRows.nameOf(row.frame)
                val tail = full.substringAfter('.', full)
                val shown = row.shownName
                if (full.contains('.')) assertTrue("$name at $width: '$shown' lost the method of '$full'", shown.endsWith(tail))
                if (shown != full) shrunk++
                assertTrue("$name at $width: ${row.nameLabel.width} < ${row.nameLabel.preferredSize.width}", row.nameLabel.width >= row.nameLabel.preferredSize.width)
            }
        }
        assertTrue("a name was shortened or wrapped somewhere: $shrunk", shrunk > 0)
        val broker = entries.first { it.first == "broker-koin/1.json" }
        val row = initiatorAt(broker.second, 290, "broker").appRows().first { it.first }
        assertEquals("OkHttpClientWebSocketConnectionEstablisher.establishConnection", io.yamsergey.dta.present.network.InitiatorRows.nameOf(row.frame))
        assertTrue(row.shownName, row.shownName.endsWith(".establishConnection"))
    }

    /** V3: a frame whose source is not in the project says so in place, where the link was. */
    fun `test a link whose source is not found shows the message`() {
        val (name, result) = entries.first { it.first == "weather-hilt/22.json" }
        val page = initiatorAt(result, 290, name)
        val row = page.appRows().first { it.linkLabel != null }
        row.markMissing()
        repeat(3) { layout(page) }
        val msg = row.missingLabel
        assertTrue(msg.text, msg.isVisible && msg.width > 0 && msg.text.contains("not in this project or its libraries"))
        assertFalse(row.linkLabel!!.isVisible)
        assertTrue(msg.toolTipText.contains(row.frame.file!!))
    }
}
