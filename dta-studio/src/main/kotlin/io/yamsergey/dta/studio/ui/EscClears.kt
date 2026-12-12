package io.yamsergey.dta.studio.ui

import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.JTree

/** Feature 055 FR-002a: Esc in a tree clears its whole selection, as "Clear selection" does. */
object EscClears {
    fun install(tree: JTree) {
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ESCAPE && !tree.isSelectionEmpty) { tree.clearSelection(); e.consume() }
            }
        })
    }
}
