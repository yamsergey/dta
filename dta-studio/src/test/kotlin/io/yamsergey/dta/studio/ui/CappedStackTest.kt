package io.yamsergey.dta.studio.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JPanel

/** D-211 (V3): a tall stack of warnings above a list leaves the list its minimum height and scrolls itself. */
class CappedStackTest : BasePlatformTestCase() {
    private fun tall(h: Int) = JPanel().apply { preferredSize = Dimension(300, h); minimumSize = Dimension(10, h) }

    fun testATallStackLeavesTheListItsMinimumHeight() {
        val list = JPanel().apply { preferredSize = Dimension(300, 400) }
        val stack = CappedStack(tall(900)) { 150 }
        val host = JPanel(BorderLayout()).apply { add(stack, BorderLayout.NORTH); add(list, BorderLayout.CENTER); setSize(420, 400) }
        host.doLayout()
        assertTrue("the list keeps 150 px at least, has ${list.height}", list.height >= 150)
        assertTrue("the stack took what is left, ${stack.height}", stack.height in 48..250)
    }

    fun testAShortStackTakesItsOwnHeightOnly() {
        val list = JPanel().apply { preferredSize = Dimension(300, 400) }
        val stack = CappedStack(tall(80)) { 150 }
        val host = JPanel(BorderLayout()).apply { add(stack, BorderLayout.NORTH); add(list, BorderLayout.CENTER); setSize(420, 400) }
        host.doLayout()
        assertEquals(80, stack.height)
        assertEquals(320, list.height)
    }
}
