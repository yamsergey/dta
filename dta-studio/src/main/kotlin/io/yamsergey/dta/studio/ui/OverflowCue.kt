package io.yamsergey.dta.studio.ui

import com.intellij.ui.components.JBViewport
import com.intellij.util.ui.UIUtil
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import javax.swing.JTextArea
import javax.swing.text.JTextComponent

/**
 * D-192 (plugin look rules, 009 FR-004a): text in a scrolling box that is wider or taller than the box is never cut in
 * silence. The viewport draws an "…" where a line runs on past the right edge, and at the bottom when more lines follow,
 * and the text's tooltip holds all of it. (Overlay scroll bars show only while scrolling, so the bar alone says nothing.)
 */
class OverflowCue : JBViewport() {
    /** Lines that run on to the right (their row, in view coordinates) and whether more lines follow below. */
    internal data class Cut(val rightRows: List<Int>, val below: Boolean) {
        val any get() = rightRows.isNotEmpty() || below
    }

    init {
        // The mark sits at the far edge, which a change of the text alone would not repaint: a new size, position or text does.
        addChangeListener { repaint() }
        addContainerListener(object : java.awt.event.ContainerAdapter() {
            override fun componentAdded(e: java.awt.event.ContainerEvent) {
                (e.child as? javax.swing.JComponent)?.addComponentListener(object : java.awt.event.ComponentAdapter() {
                    override fun componentResized(c: java.awt.event.ComponentEvent) { repaint() }
                })
            }
        })
    }

    /** The text components inside the view (the view itself when it is one), in order. */
    private fun texts(c: java.awt.Component?): List<JTextComponent> = when (c) {
        null -> emptyList()
        is JTextComponent -> listOf(c)
        is java.awt.Container -> c.components.flatMap { texts(it) }
        else -> emptyList()
    }

    internal fun cut(): Cut {
        val v = view ?: return Cut(emptyList(), false)
        val shown = Rectangle(viewPosition.x, viewPosition.y, extentSize.width, extentSize.height)
        // The laid-out height (a wrapping text's preferred height is for another width), else what the view asks for.
        val below = shown.y + shown.height < maxOf(viewSize.height, v.preferredSize.height) - 1
        val rows = mutableListOf<Int>()
        if (v is JTextArea && !v.lineWrap) {
            for (line in 0 until v.lineCount) {
                val end = (v.getLineEndOffset(line) - if (line < v.lineCount - 1) 1 else 0).coerceAtLeast(0)
                val at = runCatching { v.modelToView2D(end) }.getOrNull() ?: continue
                if (at.y + at.height > shown.y && at.y < shown.y + shown.height && at.x > shown.x + shown.width - 1) rows += at.y.toInt()
            }
        }
        return Cut(rows, below)
    }

    /** The whole text, for the tooltip, when part of it is out of sight; null when all of it shows. */
    internal fun wholeWhenCut(): String? = if (cut().any) texts(view).map { it.text }.filter { it.isNotBlank() }.joinToString("\n") else null

    // paintChildren, not paint: printing a component (a robot's screenshot, "print to image") goes through it too.
    override fun paintChildren(g: Graphics) {
        super.paintChildren(g)
        drawMarks(g, 0, 0)
    }

    /** The marks, drawn with the viewport's origin at ([dx], [dy]) in [g]. */
    fun drawMarks(g: Graphics, dx: Int, dy: Int) {
        val v = view ?: return
        val cut = cut()
        // The tooltip is the whole text while something is out of sight, and nothing while all of it shows.
        val whole = wholeWhenCut()
        texts(v).forEach { t ->
            if (t.toolTipText != whole) {
                t.toolTipText = whole
                if (whole != null) javax.swing.ToolTipManager.sharedInstance().registerComponent(t)
            }
        }
        if (!cut.any) return
        val g2 = g.create() as Graphics2D
        try {
            g2.setClip(dx, dy, width, height)
            val font = texts(v).firstOrNull()?.font ?: v.font
            val m = g2.getFontMetrics(font)
            val w = m.stringWidth(CUE) + 4
            g2.font = font
            val bg = UIUtil.getPanelBackground()
            fun mark(x: Int, y: Int) {
                g2.color = bg
                g2.fillRect(dx + x, dy + y, w, m.height)
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(CUE, dx + x + 2, dy + y + m.ascent)
            }
            for (row in cut.rightRows) mark(width - w, row - viewPosition.y)
            if (cut.below && cut.rightRows.isEmpty()) mark(width - w, height - m.height)
        } finally {
            g2.dispose()
        }
    }

    private companion object { const val CUE = "…" }
}
