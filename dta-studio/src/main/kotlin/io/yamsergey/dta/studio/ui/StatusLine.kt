package io.yamsergey.dta.studio.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.studio.toolwindow.WrappedLabel
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent

/**
 * Feature 075 rule 5: the one statement line of a tab's content, in DTA's words (sans, wrapped to the width it has,
 * never clipped). It stands next to what it is about and is reset by whoever shows other content.
 */
class StatusLine {
    val label = WrappedLabel().apply {
        foreground = JBColor.GRAY
        border = JBUI.Borders.empty(0, 0, 0, 8)
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = wrapTo(width)
        })
    }

    var text: String? = ""
        set(value) {
            field = value ?: ""
            label.html = (value ?: "").replace("&", "&amp;").replace("<", "&lt;")
            // D-408: a long name cut in a narrow window is read whole on hover.
            label.toolTipText = value?.takeIf { it.isNotEmpty() }
        }

    val value: String get() = text.orEmpty()
}
