package io.yamsergey.dta.studio.network

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.present.network.FrameLine
import io.yamsergey.dta.present.network.InitiatorRow
import io.yamsergey.dta.present.network.InitiatorRows
import io.yamsergey.dta.present.network.InitiatorView
import io.yamsergey.dta.studio.source.FrameNavigator
import io.yamsergey.dta.studio.ui.DtaColors
import io.yamsergey.dta.studio.ui.FitLabel
import io.yamsergey.dta.studio.ui.Page
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Insets
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

/**
 * Feature 079 (C2): the Initiator tab. App frames by place (`Class.method`, `File.kt:42` as a link), runs of library frames
 * folded into one line, "Show all N frames" at the end. Text that does not fit ends in an ellipsis and has the whole frame as its tooltip.
 */
internal class InitiatorPage(private val view: InitiatorView, private val navigator: FrameNavigator, private val state: InitiatorState = InitiatorState()) : Page() {
    private var showAll: Boolean
        get() = state.showAll
        set(v) { state.showAll = v }
    private val opened get() = state.opened

    init { rebuild() }

    fun toggleShowAll() { showAll = !showAll; opened.clear(); rebuild() }

    /** Opens the [index]th folded line as it is shown now. */
    fun openFold(index: Int) {
        val fold = InitiatorRows.of(view, showAll, opened).filterIsInstance<InitiatorRow.Folded>().getOrNull(index) ?: return
        opened += fold.run
        rebuild()
    }

    internal fun appRows(): List<AppFrameRow> = all(this).filterIsInstance<AppFrameRow>()
    internal fun foldLabels(): List<JBLabel> = all(this).filterIsInstance<JBLabel>().filter { it.name == FOLD }
    internal fun frameLines(): Int = all(this).count { it is AppFrameRow || it.name == LIBRARY }
    internal fun texts(): List<String> = all(this).filterIsInstance<JBLabel>().map { it.text }

    private fun all(c: java.awt.Component): List<java.awt.Component> = listOf(c) + ((c as? java.awt.Container)?.components?.flatMap(::all) ?: emptyList())

    private fun rebuild() {
        clear()
        line(JBLabel(view.header).apply { foreground = JBColor.GRAY })
        view.missing?.let { line(JBLabel("No stack: $it").apply { foreground = DtaColors.of("caveat") }, top = 4) }
        val rows = InitiatorRows.of(view, showAll, opened)
        val folds = rows.filterIsInstance<InitiatorRow.Folded>()
        rows.forEach { row ->
            when (row) {
                is InitiatorRow.App -> line(AppFrameRow(row.frame, row.first, row.name, row.link, navigator))
                is InitiatorRow.Library -> line(libraryLine(row))
                is InitiatorRow.Folded -> line(foldLine(row, folds.indexOf(row)))
                is InitiatorRow.More -> line(ActionLink(row.text) { toggleShowAll() }.apply { border = JBUI.Borders.empty(3, 0) }, top = 2)
            }
        }
        view.truncated?.let { line(JBLabel("$it more frames not captured").apply { foreground = JBColor.GRAY }, top = 4) }
        end()
        revalidate()
        repaint()
    }

    private fun libraryLine(row: InitiatorRow.Library) = FitLabel().apply {
        name = LIBRARY
        text = row.full
        toolTipText = row.full
        font = mono(Font.PLAIN)
        foreground = JBColor.GRAY
        border = JBUI.Borders.empty(3, 0)
        copyMenu(this, row.full)
    }

    private fun foldLine(row: InitiatorRow.Folded, index: Int) = FitLabel().apply {
        name = FOLD
        text = "▸ ${row.text}"
        toolTipText = "Click to show these ${row.count} frames"
        foreground = JBColor.GRAY
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = JBUI.Borders.empty(3, 0)
        addMouseListener(object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) { openFold(index) } })
    }

    companion object {
        const val FOLD = "initiator-fold"
        const val LIBRARY = "initiator-library"

        fun mono(style: Int): Font = UIUtil.getFontWithFallback(
            com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme.editorFontName, style, UIUtil.getLabelFont().size,
        )

        /** Right-click: copy the whole frame. */
        fun copyMenu(c: JComponent, text: String) {
            c.componentPopupMenu = JPopupMenu().apply { add(JMenuItem("Copy frame").apply { addActionListener { CopyPasteManager.getInstance().setContents(StringSelection(text)) } }) }
            c.inheritsPopupMenu = true
        }
    }
}

/**
 * An app frame: its [nameLabel] and, when it has a source, [linkLabel]. Beside each other when both fit in the width,
 * else the link under the name, indented. The name ends in an ellipsis when even alone it does not fit.
 */
internal class AppFrameRow(val frame: FrameLine, val first: Boolean, name: String, link: String?, private val navigator: FrameNavigator) : JPanel(null) {
    val nameLabel = FitLabel().apply {
        text = name
        toolTipText = frame.text
        font = InitiatorPage.mono(if (first) Font.BOLD else Font.PLAIN)
        foreground = JBColor.foreground()
    }
    val linkLabel: ActionLink? = link?.let { text ->
        ActionLink(text) {
            navigator.open(frame.className, frame.method, frame.file, frame.line, onMissing = {
                linkLabel?.apply { this.text = "$text — not in this project or its libraries"; isEnabled = false }
                revalidate()
            })
        }.apply {
            font = InitiatorPage.mono(Font.PLAIN)
            toolTipText = "<html>${frame.text.replace("&", "&amp;").replace("<", "&lt;")}<br>Click the file to open it · right-click to copy</html>"
        }
    }
    /** The link's whole text and the width it asks for; a shorter room cuts the text in the middle (`File…:42`), never the line number. */
    private val linkFull = link
    val linkFullWidth: Int = linkLabel?.preferredSize?.width ?: 0
    private val linkHeight: Int = linkLabel?.preferredSize?.height ?: 0
    val gap: Int = JBUI.scale(10)
    private val indent = JBUI.scale(14)
    private val vpad = JBUI.scale(2)

    init {
        isOpaque = false
        add(nameLabel)
        linkLabel?.let { add(it) }
        InitiatorPage.copyMenu(this, frame.text)
        InitiatorPage.copyMenu(nameLabel, frame.text)
        linkLabel?.let { InitiatorPage.copyMenu(it, frame.text) }
    }

    /** The name reads whole (it is not cut by an ellipsis). */
    fun nameWhole() = nameLabel.width >= nameLabel.preferredSize.width

    private fun room(): Int = width.takeIf { it > 0 } ?: parent?.let { it.width - it.insets.left - it.insets.right } ?: 0

    private fun besideFits(room: Int): Boolean =
        linkLabel == null || room <= 0 || nameLabel.preferredSize.width + gap + linkFullWidth <= room

    override fun getPreferredSize(): Dimension {
        val room = parent?.let { it.width - it.insets.left - it.insets.right }?.takeIf { it > 0 } ?: room()
        val n = nameLabel.preferredSize
        val h = if (linkLabel == null || besideFits(room)) maxOf(n.height, linkHeight, JBUI.scale(18)) + 2 * vpad
        else n.height + linkHeight + 2 * vpad
        val w = if (linkLabel == null) n.width else if (besideFits(room)) n.width + gap + linkFullWidth else maxOf(n.width, indent + linkFullWidth)
        return Dimension(w, h)
    }

    override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)
    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)

    override fun doLayout() {
        val w = width
        val link = linkLabel
        val n = nameLabel.preferredSize
        if (link == null) {
            nameLabel.setBounds(0, vpad, w, height - 2 * vpad)
            return
        }
        if (besideFits(w)) {
            fitLink(link, linkFullWidth)
            link.setBounds(w - linkFullWidth, vpad, linkFullWidth, height - 2 * vpad)
            nameLabel.setBounds(0, vpad, w - linkFullWidth - gap, height - 2 * vpad)
        } else {
            nameLabel.setBounds(0, vpad, w, n.height)
            val lw = minOf(linkFullWidth, (w - indent).coerceAtLeast(0))
            fitLink(link, lw)
            link.setBounds(indent, vpad + n.height, lw, linkHeight)
        }
    }

    private fun fitLink(link: ActionLink, room: Int) {
        val full = linkFull ?: return
        val fm = link.getFontMetrics(link.font)
        val extra = linkFullWidth - fm.stringWidth(full)
        val shown = if (room >= linkFullWidth) full else io.yamsergey.dta.studio.ui.ClassNameFit.middle(full, { fm.stringWidth(it) + extra }, room)
        if (shown != link.text && link.isEnabled) link.text = shown
    }

    override fun getInsets(): Insets = Insets(0, 0, 0, 0)
}

/** What the person opened in an entry's Initiator: kept while the same entry is read again, new for another entry. */
internal class InitiatorState {
    var showAll = false
    val opened = mutableSetOf<Int>()
}
