package io.yamsergey.dta.studio.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Component
import java.awt.Container
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Feature 075: in the narrow tab a click anywhere on the combo line opens the list. Swing gives a click to the deepest component that listens to
 * the mouse, and a tooltip makes its component listen: set on the caption, it took every click on the text (robot IDE, 2026-12-17).
 */
class NavSplitClickTest : BasePlatformTestCase() {
    private fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }

    private fun clicked(root: JComponent, x: Int, y: Int): Component? =
        generateSequence(SwingUtilities.getDeepestComponentAt(root, x, y)) { it.parent }.firstOrNull { it.mouseListeners.isNotEmpty() }

    fun `test a click on the text, the arrow or the edge of the combo reaches the combo`() {
        val nav = NavSplit(JPanel(), JPanel(), { "ViewModels · 7" }, "dta.test.split.click", 0.3f)
        nav.setSize(420, 300)
        layout(nav); layout(nav)
        assertTrue(nav.narrow)
        val combo = nav.comboLine
        val y = combo.height / 2
        listOf(2, 30, combo.width / 2, combo.width - 15, combo.width - 2).forEach { x ->
            assertSame("the click at $x of ${combo.width}", combo, clicked(combo, x, y))
        }
        assertEquals("the whole caption is the line's tooltip", "ViewModels · 7", combo.toolTipText)
    }
}
