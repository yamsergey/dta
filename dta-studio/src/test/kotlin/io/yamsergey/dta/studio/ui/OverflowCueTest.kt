package io.yamsergey.dta.studio.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import java.awt.BorderLayout
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants

/** D-192: text that a scrolling box does not show is said ("…" and the whole text in the tooltip), never cut in silence. */
class OverflowCueTest : BasePlatformTestCase() {
    private fun box(text: String, width: Int, height: Int): Pair<JBScrollPane, OverflowCue> {
        val area = JBTextArea(text).apply { isEditable = false; lineWrap = false }
        val pane = JBScrollPane(area, ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED)
        val cue = OverflowCue()
        pane.setViewport(cue)
        cue.view = area
        JPanel(BorderLayout()).apply { add(pane, BorderLayout.CENTER); setSize(width, height) }.also { it.doLayout(); pane.doLayout() }
        cue.doLayout(); area.setSize(area.preferredSize.width, area.preferredSize.height)
        return pane to cue
    }

    fun testALineWiderThanTheBoxIsMarkedAndTheTooltipHasTheWholeText() {
        val text = "claude mcp add --scope user --transport http dta \\\n  http://127.0.0.1:7341/mcp \\\n  --header \"Authorization: Bearer ••••••••\""
        val (_, cue) = box(text, 120, 80)
        val cut = cue.cut()
        assertTrue("lines run on past the right edge: $cut", cut.rightRows.isNotEmpty())
        assertEquals(text, cue.wholeWhenCut())
    }

    fun testATextThatFitsHasNoMarkAndNoTooltip() {
        val (_, cue) = box("short", 400, 80)
        assertFalse(cue.cut().any)
        assertNull(cue.wholeWhenCut())
    }

    fun testABlockCutAtTheBottomIsMarked() {
        val lines = (1..12).joinToString("\n") { "line $it of the statement" }
        val block = CappedBlock(listOf(WrappingText(lines, java.awt.Color.GRAY)), 0.25, maxLines = 3)
        JPanel(BorderLayout()).apply { add(block, BorderLayout.NORTH); setSize(404, 583) }.also { it.doLayout(); block.doLayout() }
        val cue = block.viewport as OverflowCue
        assertTrue("more lines below: ${cue.cut()}", cue.cut().below)
        assertTrue(cue.wholeWhenCut()!!.contains("line 12 of the statement"))
    }
}
