package io.yamsergey.dta.studio.ui

import com.intellij.util.ui.JBUI
import java.awt.Font
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode

/** The text of a tree row beside its icon and its count ([CountedTreeRenderer]): whole, or ending in "…" at the room it has, never clipped by the pane. */
object TreeRowFit {
    /** The gap between a row's text and its count, and the count's own from the row's end (the selection's rounded end is inside it). */
    const val COUNT_GAP = 8
    const val COUNT_END = 14

    /**
     * The room of a row's text; from the row's depth: the tree asks the renderer for its geometry, so the renderer never asks it back. 0: the
     * tree has no width yet (nothing is cut then).
     */
    fun room(tree: JTree, value: Any?, font: Font, count: String): Int {
        val width = VisibleWidth.of(tree)
        if (width <= 0) return 0
        val ui = tree.ui as? javax.swing.plaf.basic.BasicTreeUI
        val depth = ((value as? DefaultMutableTreeNode)?.level ?: 1) - (if (tree.isRootVisible) 0 else 1)
        val x = depth * ((ui?.leftChildIndent ?: 0) + (ui?.rightChildIndent ?: 0)) + JBUI.scale(20)
        val taken = if (count.isEmpty()) 0 else tree.getFontMetrics(font).stringWidth(count) + JBUI.scale(COUNT_GAP + COUNT_END)
        return (width - x - JBUI.scale(24) - taken).coerceAtLeast(1)
    }

    fun fit(tree: JTree, text: String, font: Font, room: Int): String {
        val m = tree.getFontMetrics(font)
        return if (room <= 0 || m.stringWidth(text) <= room) text else ClassNameFit.end(text, { m.stringWidth(it) }, room)
    }
}
