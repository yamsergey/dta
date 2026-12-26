package io.yamsergey.dta.studio.toolwindow

import com.intellij.ui.components.JBLabel
import java.awt.Dimension
import javax.swing.JComponent

/**
 * A line that asks for no more width than there is for it, so it ends in "…" instead of being cut at the edge; the tooltip
 * says it whole. [room] is the width it may take, 0 while not known: by default that of its row's container, less the row's
 * gaps (the row itself is only as wide as what it was asked to hold).
 */
class FittedLabel(text: String, private val room: (FittedLabel) -> Int = ::inRow) : JBLabel(text) {
    init {
        toolTipText = text
    }

    override fun getPreferredSize(): Dimension {
        val asked = super.getPreferredSize()
        val max = room(this)
        return if (max > 0 && asked.width > max) Dimension(max, asked.height) else asked
    }

    /** A row that lays out by minimum sizes must not get the whole line either. */
    override fun getMinimumSize(): Dimension = preferredSize

    private companion object {
        fun inRow(label: FittedLabel): Int {
            val row = label.parent as? JComponent ?: return 0
            val container = row.parent as? JComponent ?: return 0
            val gap = (row.layout as? java.awt.FlowLayout)?.hgap ?: 0
            return container.width - container.insets.left - container.insets.right - row.insets.left - row.insets.right - 2 * gap
        }
    }
}
