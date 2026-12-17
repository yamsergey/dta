package io.yamsergey.dta.studio.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.treeStructure.Tree
import javax.swing.tree.DefaultMutableTreeNode

/** Feature 075 (round 1 boards): a tree row's count stands at the right edge of the row, not after the name. */
class CountedTreeRendererTest : BasePlatformTestCase() {
    private val renderer = object : CountedTreeRenderer() {
        override fun customize(c: ColoredTreeCellRenderer, value: Any?): String {
            c.append("${(value as DefaultMutableTreeNode).userObject}")
            return if (value.userObject == "orders") "3" else ""
        }
    }

    private fun row(name: String): CountedTreeRenderer.Row {
        val tree = Tree(DefaultMutableTreeNode("root"))
        val c = renderer.getTreeCellRendererComponent(tree, DefaultMutableTreeNode(name), false, false, true, 0, false) as CountedTreeRenderer.Row
        c.setSize(300, 25)
        c.doLayout()
        return c
    }

    fun `test the count is at the right edge of the row`() {
        val r = row("orders")
        assertEquals("orders 3", r.text)
        val count = r.countBounds
        assertEquals(300, count.x + count.width)
    }

    fun `test a row without a count has none`() {
        assertEquals("customers", row("customers").text)
    }

    // A row without a count asked for the count's gaps too, so the tree made it wider than its pane: a cut at the right edge (robot IDE, vmtrunc 2026-12-17).
    fun `test a row without a count asks no more width than its text`() {
        val tree = Tree(DefaultMutableTreeNode("root"))
        val row = renderer.getTreeCellRendererComponent(tree, DefaultMutableTreeNode("customers"), false, false, true, 0, false) as java.awt.Container
        assertEquals("the row is its text", row.components.first().preferredSize.width, row.preferredSize.width)
        val counted = renderer.getTreeCellRendererComponent(tree, DefaultMutableTreeNode("orders"), false, false, true, 0, false) as java.awt.Container
        assertTrue("a row with a count keeps its gaps", counted.preferredSize.width > counted.components.first().preferredSize.width + 20)
    }
}
