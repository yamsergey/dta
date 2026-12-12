package io.yamsergey.dta.studio.ui

import com.intellij.ui.components.JBScrollPane
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.ScrollPaneConstants

/**
 * D-211 (V3): a stack of rows above a list (the Layout tab's toolbar, banners and summary) that leaves the list
 * [reserve] pixels of its parent's height at least: the stack takes its own height, and past that it scrolls, so a
 * long warning at a narrow width never squeezes the tree to nothing.
 */
class CappedStack(content: JComponent, private val reserve: () -> Int) : JBScrollPane(
    Holder(content), ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
) {
    init {
        border = null
        viewportBorder = null
        isOpaque = false
        viewport.isOpaque = false
    }

    override fun getPreferredSize(): Dimension {
        val natural = viewport.view.preferredSize.height + insets.top + insets.bottom
        val parentHeight = parent?.height ?: 0
        val cap = if (parentHeight > 0) maxOf(MIN, parentHeight - reserve()) else Int.MAX_VALUE
        return Dimension(super.getPreferredSize().width, minOf(natural, cap))
    }

    override fun getMinimumSize(): Dimension = Dimension(0, minOf(MIN, preferredSize.height))

    /** The content at the width of the viewport, at its own height. */
    private class Holder(content: JComponent) : JPanel(BorderLayout()), Scrollable {
        init { add(content, BorderLayout.NORTH); isOpaque = false }
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(r: Rectangle, o: Int, d: Int) = 16
        override fun getScrollableBlockIncrement(r: Rectangle, o: Int, d: Int) = 64
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }

    private companion object { const val MIN = 48 }
}
