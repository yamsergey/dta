package io.yamsergey.dta.studio.ui

import com.intellij.ui.JBSplitter
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import javax.swing.JComponent

/** The width, in unscaled pixels, below which a master and its detail are never side by side. */
private const val SIDE_BY_SIDE_FROM = 500

/** The width, in unscaled pixels, the master (a list, a tree, a table) stays usable at. */
private const val MASTER_MIN = 200

/**
 * A master–detail split that follows the space (features 031, 032): the detail beside the master
 * in a wide low window (the usual bottom tool window), below it in a tall one or one too narrow for
 * both (the master's usable width and the detail's minimum); proportion remembered.
 */
fun adaptiveSplitter(key: String, proportion: Float, master: JComponent, detail: JComponent): JBSplitter {
    master.minimumSize = Dimension(JBUI.scale(MASTER_MIN), master.minimumSize.height)
    return object : JBSplitter(true, key, proportion) {
        // Decided at each layout, from the size the split has now and what its parts ask for.
        override fun doLayout() {
            val both = master.minimumSize.width + detail.minimumSize.width + dividerWidth
            val vertical = height > width / 2 || width in 1 until maxOf(JBUI.scale(SIDE_BY_SIDE_FROM), both)
            if (orientation != vertical) orientation = vertical
            super.doLayout()
        }
    }.apply {
        firstComponent = master
        secondComponent = detail
    }
}
