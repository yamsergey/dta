package io.yamsergey.dta.studio.ui

import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * D-209 (055 FR-002a): in the IDE a Swing key listener never sees Esc (the IDE's keymap takes it first), so Esc in the
 * tree is an action registered on the tree: it is there, it is enabled only while something is selected, and it clears.
 */
class EscClearsTest : BasePlatformTestCase() {
    private fun tree(): JTree {
        val root = DefaultMutableTreeNode("root").apply { add(DefaultMutableTreeNode("a")); add(DefaultMutableTreeNode("b")) }
        return JTree(DefaultTreeModel(root)).apply { expandRow(0) }
    }

    fun testEscIsAnActionOnTheTreeThatClearsTheSelection() {
        val tree = tree()
        EscClears.install(tree)
        val actions = ActionUtil.getActions(tree)
        assertEquals("one action registered on the tree: $actions", 1, actions.size)
        val esc = actions.single()
        tree.selectionPaths = arrayOf(TreePath(tree.model.root), tree.getPathForRow(1))
        val on = TestActionEvent.createTestEvent(esc)
        esc.update(on)
        assertTrue("enabled while something is selected", on.presentation.isEnabled)
        esc.actionPerformed(on)
        assertTrue("the whole selection is cleared", tree.isSelectionEmpty)
        val off = TestActionEvent.createTestEvent(esc)
        esc.update(off)
        assertFalse("with nothing selected Esc is left to the IDE", off.presentation.isEnabled)
    }
}
