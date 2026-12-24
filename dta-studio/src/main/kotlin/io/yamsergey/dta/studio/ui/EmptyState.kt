package io.yamsergey.dta.studio.ui

import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBUI
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Feature 075 rule 4: the one empty state of a pane: a short phrase, centred, in DTA's words (sans, wrapped,
 * never clipped). [text] is what it says. Feature 079: [mascot] puts the mascot above it (64 px in a narrow
 * pane, 88 px in a wide one) and [hint] adds a second, grey line below.
 */
class EmptyState(text: String = "", mascot: Boolean = false) : JPanel(GridBagLayout()) {
    private val label = JBLabel("", SwingConstants.CENTER).apply { foreground = JBColor.GRAY }
    private val hintLabel = JBLabel("", SwingConstants.CENTER).apply { foreground = JBColor.GRAY; isVisible = false }
    private val mascotLabel = MascotView().apply { isVisible = false }

    var text: String = ""
        set(value) {
            field = value
            render()
        }

    /** A second line under [text], in grey; empty for none. */
    var hint: String = ""
        set(value) {
            field = value
            render()
        }

    /** The mascot above the text. */
    var mascot: Boolean = mascot
        set(value) {
            field = value
            render()
        }

    /** Feature 080: a component under the hint (a button and lines of its own); it counts in whether the mascot fits. */
    var extra: javax.swing.JComponent? = null
        set(value) {
            field?.let { remove(it) }
            field = value
            value?.let { add(it, GridBagConstraints().apply { gridy = 3; anchor = GridBagConstraints.CENTER; insets = JBUI.insetsTop(14) }) }
            render()
        }

    /** How many times a change asked for a new layout (a component without a peer cannot say it is invalid). */
    internal var layoutRequests = 0
        private set

    val mascotShown: Boolean get() = mascotLabel.isVisible
    val mascotIcon: Icon? get() = mascotLabel.icon

    init {
        add(mascotLabel, GridBagConstraints().apply { gridy = 0; anchor = GridBagConstraints.CENTER; insets = JBUI.insetsBottom(12) })
        add(label, GridBagConstraints().apply { gridy = 1; anchor = GridBagConstraints.CENTER })
        add(hintLabel, GridBagConstraints().apply { gridy = 2; anchor = GridBagConstraints.CENTER; insets = JBUI.insetsTop(6) })
        addComponentListener(object : ComponentAdapter() {
            // The icon and the texts change with the size: lay out again here, or the mascot's label keeps the size it had and clips it.
            override fun componentResized(e: ComponentEvent) { render(); invalidate(); doLayout() }
        })
        this.text = text
    }

    private fun render() {
        // The phrase wraps inside the pane, 24 px from each edge, and never past a readable line.
        val room = (width - JBUI.scale(48)).takeIf { it > 0 }?.coerceAtMost(JBUI.scale(420)) ?: JBUI.scale(320)
        // Swing's HTML reads a CSS px as a point (96/72 pixels).
        fun html(s: String) = if (s.isEmpty()) "" else "<html><body style='width: ${room * 72 / 96}px; text-align: center'>${escape(s)}</body></html>"
        label.text = html(text)
        label.accessibleContext.accessibleName = text
        hintLabel.text = html(hint)
        hintLabel.isVisible = hint.isNotEmpty()
        // The full size of its width class; smaller only in a pane narrower than the image itself, and then it is scaled whole, never cut.
        val size = JBUI.scale(if (width in 1 until JBUI.scale(700)) 64 else 88).let { if (width in 1 until it) width else it }
        // The mascot goes when the pane has no room for it and the text: nothing is clipped (079).
        val fits = height <= 0 || height >= size + JBUI.scale(12) + label.preferredSize.height + (if (hint.isNotEmpty()) JBUI.scale(6) + hintLabel.preferredSize.height else 0) +
            (extra?.let { JBUI.scale(14) + it.preferredSize.height } ?: 0)
        mascotLabel.isVisible = mascot && fits
        mascotLabel.icon = if (mascot && fits) scaledTo(MASCOT, size) else null
        // The panels set the mascot, text and hint of a pane that is laid out already: ask for a new layout, or the labels keep their old
        // bounds and clip the mascot (D-329).
        layoutRequests++
        invalidate(); revalidate(); repaint()
    }

    /** The mascot: asks for its icon's full size (never less) and paints the whole icon inside whatever bounds it gets. */
    private class MascotView : javax.swing.JComponent() {
        var icon: Icon? = null
            set(value) { field = value; invalidate() }

        init { name = "mascot"; isOpaque = false }

        override fun getPreferredSize() = icon?.let { java.awt.Dimension(it.iconWidth, it.iconHeight) } ?: java.awt.Dimension(0, 0)
        override fun getMinimumSize() = preferredSize

        override fun paintComponent(g: java.awt.Graphics) {
            val i = icon ?: return
            if (width >= i.iconWidth && height >= i.iconHeight) {
                i.paintIcon(this, g, (width - i.iconWidth) / 2, (height - i.iconHeight) / 2)
            } else {
                // Bounds smaller than the image (a layout that is behind): scale to fit, never cut.
                val side = minOf(width, height).coerceAtLeast(1)
                val scaled = scaledTo(i, side)
                scaled.paintIcon(this, g, (width - side) / 2, (height - side) / 2)
            }
        }
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")

    private companion object {
        /** mascot.svg's own size (its width/height attributes). The loaded icon can report 1 px before it is first painted (headless CI), so the factor never reads it. */
        const val MASCOT_PX = 96

        /** The icon scaled to [side] px as a whole: IconUtil.toSize crops an SVG whose view box differs from its size. */
        fun scaledTo(icon: Icon, side: Int): Icon = IconUtil.scale(icon, null, side.toFloat() / MASCOT_PX)

        val MASCOT: Icon by lazy { IconLoader.getIcon("/icons/mascot.svg", EmptyState::class.java.classLoader) }
    }
}
