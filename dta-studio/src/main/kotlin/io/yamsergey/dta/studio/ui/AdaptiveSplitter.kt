package io.yamsergey.dta.studio.ui

import com.intellij.ui.JBSplitter
import com.intellij.util.ui.JBUI
import javax.swing.JComponent

/** The width, in unscaled pixels, below which a master and its detail do not both fit side by side. */
private const val SIDE_BY_SIDE_FROM = 500

/**
 * A master–detail split that follows the space (features 031, 032): the detail beside the master
 * in a wide low window (the usual bottom tool window), below it in a tall or a narrow one; proportion remembered.
 */
fun adaptiveSplitter(key: String, proportion: Float, master: JComponent, detail: JComponent): JBSplitter = object : JBSplitter(true, key, proportion) {
    // Decided at each layout, from the size the split has now.
    override fun doLayout() {
        val vertical = height > width / 2 || width in 1 until JBUI.scale(SIDE_BY_SIDE_FROM)
        if (orientation != vertical) orientation = vertical
        super.doLayout()
    }
}.apply {
    firstComponent = master
    secondComponent = detail
}
