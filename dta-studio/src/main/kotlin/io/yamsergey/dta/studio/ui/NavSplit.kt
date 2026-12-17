package io.yamsergey.dta.studio.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Feature 075 rule 2: a navigation list (a store tree, the sections) beside its content; below 700 px the list is not
 * shown, one combo line above the content names the chosen part and opens the list as a popup, and the content gets
 * the whole width. [caption] says what the combo shows (called again by [refreshCaption]); [mono] sets it in the
 * editor's font (names from the app).
 */
class NavSplit(
    private val nav: JComponent,
    private val content: JComponent,
    private val caption: () -> String,
    splitKey: String,
    proportion: Float,
    mono: Boolean = false,
) : JPanel(BorderLayout()) {
    private val navScroll = JBScrollPane(nav)
    // The divider takes the panel's colour as a light/dark pair: left to the platform it came out as a white bar in a dark theme (robot IDE, 2026-11-27).
    private val split = JBSplitter(false, splitKey, proportion).apply {
        // The content's widest part (a combo of long names, a wide table) does not push the list out of the window (D-243 V3).
        setHonorComponentsMinimumSize(false)
        divider.isOpaque = true
        divider.background = JBColor(java.awt.Color(0xF7, 0xF8, 0xFA), java.awt.Color(0x2B, 0x2D, 0x30))
    }
    private val captionLabel = JBLabel(" ").apply { if (mono) font = monoFont() }
    private val combo = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(3, 8))
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        add(captionLabel, BorderLayout.CENTER)
        add(JBLabel(AllIcons.General.ArrowDown), BorderLayout.EAST)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = openList()
        })
    }
    private val comboRow = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(6, 10, 2, 10)
        add(combo, BorderLayout.CENTER)
    }
    private var popup: JBPopup? = null

    /** True while the list is the combo (the window is narrower than 700 px). */
    var narrow: Boolean = false
        private set

    /** The combo's text now (the tests read it). */
    val comboText: String get() = captionLabel.text

    /** The combo line, shown or not (the tests read it). */
    internal val comboLine: JComponent get() = combo

    init {
        arrange(false)
    }

    /**
     * D-309: a theme switch reaches only what is in the hierarchy. The wide layout keeps the combo out of it and the narrow one the list, so the
     * look and feel is applied to both here. Called from the constructor of the super class, before the fields exist.
     */
    override fun updateUI() {
        super.updateUI()
        @Suppress("SENSELESS_COMPARISON")
        if (popup == null && comboRow != null && navScroll != null) listOf(comboRow, navScroll).filter { it.parent == null }.forEach { javax.swing.SwingUtilities.updateComponentTreeUI(it) }
    }

    // Decided at each layout, from the width the window has now (the window's resizing is one).
    override fun doLayout() {
        val n = NavMode.narrow(JBUI.unscale(width))
        if (n != narrow) arrange(n)
        super.doLayout()
    }

    private fun arrange(narrow: Boolean) {
        this.narrow = narrow
        close()
        removeAll()
        if (narrow) {
            split.firstComponent = null
            split.secondComponent = null
            add(comboRow, BorderLayout.NORTH)
            add(content, BorderLayout.CENTER)
            refreshCaption()
        } else {
            split.firstComponent = navScroll
            split.secondComponent = content
            add(split, BorderLayout.CENTER)
        }
        revalidate()
        repaint()
    }

    /** The combo says the chosen part again (call after the selection or its counts changed). */
    fun refreshCaption() {
        captionLabel.text = caption().ifEmpty { " " }
        // On the line, not on the label: a component with a tooltip listens to the mouse and would take the click that opens the list.
        combo.toolTipText = captionLabel.text
    }

    /** Opens the list under the combo. */
    fun openList() {
        if (!narrow || popup?.isDisposed == false) return
        navScroll.preferredSize = Dimension(combo.width.coerceAtLeast(JBUI.scale(240)), JBUI.scale(300))
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(navScroll, nav)
            .setRequestFocus(true).setResizable(true).setMovable(false).setCancelOnClickOutside(true).createPopup()
            .also { it.showUnderneathOf(combo) }
    }

    /** Closes the popup (a part was chosen). */
    fun close() {
        popup?.cancel()
        popup = null
    }
}
