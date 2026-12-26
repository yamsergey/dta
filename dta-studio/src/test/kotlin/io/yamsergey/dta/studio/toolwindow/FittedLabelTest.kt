package io.yamsergey.dta.studio.toolwindow

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.FlowLayout
import javax.swing.JPanel

/** The body header of the Network detail: its line ("response · application/octet-stream · 0 B") stays inside a narrow pane. */
class FittedLabelTest : BasePlatformTestCase() {
    fun testALineWiderThanThePaneEndsInsideItAndIsSaidWhole() {
        val line = "response · application/octet-stream · 0 B · and a good deal more than a narrow pane holds"
        val label = FittedLabel(line)
        val header = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(label) }
        val pane = JPanel(LineOrStack(8)).apply { add(header); add(JPanel().apply { preferredSize = java.awt.Dimension(200, 20) }) }
        for (width in listOf(260, 2000, 260)) {
            pane.setSize(width, 60)
            pane.doLayout()
            header.doLayout()
            val right = label.x + label.width
            val row: Int = header.width
            assertTrue("$width: label ${label.bounds} in header $row", label.width > 0 && right <= row)
            assertTrue("$width: header $row in the pane", row <= width)
            assertEquals(line, label.toolTipText)
        }
        assertEquals(label.preferredSize.width, label.width)
    }
}
