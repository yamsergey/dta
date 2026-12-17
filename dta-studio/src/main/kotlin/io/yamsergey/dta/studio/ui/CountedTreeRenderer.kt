package io.yamsergey.dta.studio.ui

import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Rectangle
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.TreeCellRenderer

/**
 * Feature 075: a tree row with an icon and name at the left and its count (a number, a size, "none") at the right
 * edge in muted text, as the round 1 boards draw it. [customize] fills the left part and returns the count.
 */
abstract class CountedTreeRenderer : TreeCellRenderer {
    private var count = ""
    private val left = object : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(t: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            count = customize(this, value)
        }
    }
    private val label = JBLabel().apply { foreground = JBColor.GRAY; border = JBUI.Borders.empty(0, TreeRowFit.COUNT_GAP, 0, TreeRowFit.COUNT_END) }
    private val row = Row()

    /** The row's panel; [text] is what it says ("name count"), [countBounds] where the count stands. */
    inner class Row : JPanel(BorderLayout()) {
        init { add(left, BorderLayout.CENTER); add(label, BorderLayout.EAST) }
        val text: String get() = (left.toString().trim() + " " + label.text.trim()).trim()
        /** The row's own text without its count. */
        val leftText: String get() = left.getCharSequence(false).toString()
        val countBounds: Rectangle get() = label.bounds
    }

    /** Fills [c] (icon, font, text) for [value]; returns its count, or "". */
    abstract fun customize(c: ColoredTreeCellRenderer, value: Any?): String

    override fun getTreeCellRendererComponent(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, rowIndex: Int, hasFocus: Boolean): java.awt.Component {
        left.getTreeCellRendererComponent(tree, value, selected, expanded, leaf, rowIndex, hasFocus)
        label.text = count
        // No count, no gaps: the row is as wide as its text and the tree does not run it past the pane.
        label.isVisible = count.isNotEmpty()
        label.font = left.font
        row.isOpaque = left.isOpaque
        row.background = left.background
        label.foreground = if (selected) left.foreground else JBColor.GRAY
        return row
    }
}
