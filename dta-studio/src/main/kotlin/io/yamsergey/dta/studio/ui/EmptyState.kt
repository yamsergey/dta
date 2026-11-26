package io.yamsergey.dta.studio.ui

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Feature 075 rule 4: the one empty state of a pane: a short phrase, centred, in DTA's words (sans, wrapped,
 * never clipped). [text] is what it says.
 */
class EmptyState(text: String = "") : JPanel(GridBagLayout()) {
    private val label = JBLabel("", SwingConstants.CENTER).apply { foreground = JBColor.GRAY }

    var text: String = ""
        set(value) {
            field = value
            render()
        }

    init {
        add(label, GridBagConstraints().apply { anchor = GridBagConstraints.CENTER })
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = render()
        })
        this.text = text
    }

    private fun render() {
        // The phrase wraps inside the pane, 24 px from each edge, and never past a readable line.
        val room = (width - JBUI.scale(48)).takeIf { it > 0 }?.coerceAtMost(JBUI.scale(420)) ?: JBUI.scale(320)
        // Swing's HTML reads a CSS px as a point (96/72 pixels).
        label.text = if (text.isEmpty()) "" else "<html><body style='width: ${room * 72 / 96}px; text-align: center'>${escape(text)}</body></html>"
        label.accessibleContext.accessibleName = text
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
}
