package io.yamsergey.dta.studio.ui

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.util.Disposer
import java.awt.event.HierarchyEvent
import javax.swing.JComponent

/**
 * D-309: an editor field (the Network query line) keeps the colour scheme it was made with when the theme is switched while it
 * is open: black text on the dark theme, pale on the light one. While [install]ed on a showing component it takes the global scheme
 * again at every theme or scheme change.
 */
object ThemeFollow {
    fun refresh(editor: Editor?) {
        val ex = editor as? EditorEx ?: return
        if (ex.isDisposed) return
        ex.colorsScheme = EditorColorsManager.getInstance().globalScheme
        ex.reinitSettings()
        ex.component.repaint()
    }

    /** [editor] is read at each change (an editor field makes its editor late and may remake it). */
    fun install(component: JComponent, editor: () -> Editor?) {
        var disposable: com.intellij.openapi.Disposable? = null
        fun now() = ApplicationManager.getApplication().invokeLater { refresh(editor()) }
        component.addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() == 0L) return@addHierarchyListener
            if (component.isShowing && disposable == null) {
                val d = Disposer.newDisposable("DTA theme follow")
                disposable = d
                val bus = ApplicationManager.getApplication().messageBus.connect(d)
                bus.subscribe(LafManagerListener.TOPIC, LafManagerListener { now() })
                bus.subscribe(EditorColorsManager.TOPIC, EditorColorsListener { _: EditorColorsScheme? -> now() })
                // It may have changed while it was not showing.
                now()
            } else if (!component.isShowing) {
                disposable?.let { Disposer.dispose(it) }
                disposable = null
            }
        }
    }
}
