package io.yamsergey.dta.studio.ui

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.project.DumbAwareAction
import java.awt.event.KeyEvent
import javax.swing.JTree
import javax.swing.KeyStroke

/**
 * Feature 055 FR-002a: Esc in a tree clears its whole selection, as "Clear selection" does.
 * D-209: a Swing key listener on the tree never sees Esc inside the IDE (its keymap takes the key first and
 * hides the tool window or focuses the editor), so Esc is an action registered on the tree. It is
 * enabled only while something is selected, so with nothing selected Esc still does the IDE's own.
 */
object EscClears {
    fun install(tree: JTree) {
        object : DumbAwareAction() {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) { e.presentation.isEnabled = !tree.isSelectionEmpty }
            override fun actionPerformed(e: AnActionEvent) = tree.clearSelection()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0)), tree)
    }
}
