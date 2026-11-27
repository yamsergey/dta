package io.yamsergey.dta.studio.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import javax.swing.JPanel

/** Feature 075: in a dark theme the divider between the list and the content is not a white bar (seen in the robot IDE). */
class NavSplitDividerTest : BasePlatformTestCase() {
    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())

    private fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }

    fun `test the divider column has no light pixel in a dark theme`() {
        val wasDark = JBColor.isBright().not()
        JBColor.setDark(true)
        try {
            val nav = NavSplit(JPanel().apply { background = Color(0x1E, 0x1F, 0x22) }, JPanel().apply { background = Color(0x1E, 0x1F, 0x22) }, { "x" }, "dta.test.split", 0.3f)
            val root = JPanel(java.awt.BorderLayout()).apply { background = Color(0x2B, 0x2D, 0x30); add(nav) }
            root.setSize(900, 300)
            layout(root)
            val splitter = all(root).filterIsInstance<JBSplitter>().first()
            val d = splitter.divider
            val image = BufferedImage(900, 300, BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            try { root.paint(g) } finally { g.dispose() }
            val b = d.bounds.let { java.awt.Rectangle(javax.swing.SwingUtilities.convertPoint(splitter, it.x, it.y, root), it.size) }
            val light = (b.x until b.x + b.width).flatMap { x -> (b.y until b.y + b.height).map { y -> Color(image.getRGB(x, y)) } }.count { (it.red + it.green + it.blue) / 3 > 200 }
            assertEquals("light pixels in the divider $b", 0, light)
        } finally {
            JBColor.setDark(wasDark)
        }
    }
}
