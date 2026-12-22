package io.yamsergey.dta.studio.ui

import com.intellij.util.ui.JBUI
import io.yamsergey.dta.present.data.ColumnWidths
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.JViewport
import javax.swing.event.ChangeEvent
import javax.swing.event.TableColumnModelEvent
import javax.swing.event.TableColumnModelListener
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent

/**
 * Feature 079 (E2): the columns of a Data table. After each load the widths are those of [ColumnWidths] (content up to a cap,
 * the widest column takes the rest of the window); a table nobody dragged follows its window when it grows. The person's widths
 * (a drag, a double-click on a border, "Fit all columns" in the header menu) are kept for the session per [key] (store and table)
 * and put back after the next page, an edit or opening the table again. The table never shrinks columns to fit: it scrolls sideways.
 */
class TableWidths(private val table: MonoTable, private val rows: () -> List<List<String>>) {
    /** Widths the person set. Computed widths are not kept: they follow the content. */
    private class Kept(val headers: List<String>, var widths: List<Int>)

    private val kept = HashMap<String, Kept>()
    private var key: String? = null
    private var applying = false
    private var viewportAtFit = -1

    init {
        table.autoResizeMode = JTable.AUTO_RESIZE_OFF
        table.onLayout = { refit() }
        val header = table.tableHeader
        header.componentPopupMenu = JPopupMenu().apply { add(JMenuItem("Fit all columns").apply { addActionListener { fitAll() } }) }
        // The mockup's hover on a border: how to resize it and where Fit all columns is. Elsewhere in the header: no tip.
        // The tooltip manager reads the tip as the pointer moves: this listener goes before it (the header registers itself first),
        // so every move shows the tip of where the pointer now is.
        javax.swing.ToolTipManager.sharedInstance().unregisterComponent(header)
        header.addMouseMotionListener(object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) { header.toolTipText = if (borderIndexAt(e.x) >= 0) BORDER_TIP else "" }
        })
        header.addMouseListener(object : MouseAdapter() {
            override fun mouseExited(e: MouseEvent) { header.toolTipText = "" }
        })
        header.toolTipText = ""
        javax.swing.ToolTipManager.sharedInstance().registerComponent(header)
        header.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2) fitBorderAt(e.x) }
        })
        table.columnModel.addColumnModelListener(object : TableColumnModelListener {
            override fun columnMarginChanged(e: ChangeEvent) { if (!applying && header.resizingColumn != null) person() }
            override fun columnAdded(e: TableColumnModelEvent) {}
            override fun columnRemoved(e: TableColumnModelEvent) {}
            override fun columnMoved(e: TableColumnModelEvent) {}
            override fun columnSelectionChanged(e: javax.swing.event.ListSelectionEvent) {}
        })
    }

    /** The table's columns have just been (re)built for [key] (a store and table): the kept widths when it has them, else the fit. */
    fun apply(key: String) {
        this.key = key
        val headers = headers()
        val k = kept[key]
        if (k != null && k.headers == headers) set(k.widths) else fit()
        viewportAtFit = viewport()
    }

    /** "Fit all columns": the content widths again, for the window as it is. */
    fun fitAll() { val k = key ?: return; kept.remove(k); fit(); viewportAtFit = viewport() }

    private fun headers() = (0 until table.columnCount).map { table.getColumnName(it) }
    private fun viewport(): Int = (table.parent as? JViewport)?.width ?: 0

    private fun fit() { set(ColumnWidths.fit(headers(), rows(), { cellWidth(table, 0, it) }, min(), cap(), viewport(), header = { headerWidth(table, it) })) }

    private fun set(widths: List<Int>) {
        if (widths.size != table.columnCount) return
        applying = true
        try {
            widths.forEachIndexed { i, w -> table.columnModel.getColumn(i).also { it.preferredWidth = w; it.width = w } }
        } finally { applying = false }
    }

    private fun person() {
        val k = key ?: return
        kept[k] = Kept(headers(), (0 until table.columnCount).map { table.columnModel.getColumn(it).width })
    }

    /** A table nobody dragged follows its window: fitted again when the window is another width. */
    private fun refit() {
        if (key == null || kept.containsKey(key) || viewport() == viewportAtFit) return
        fit()
        viewportAtFit = viewport()
    }

    /** A double-click on the border right of a column: that column as wide as its content, within the minimum and the cap. */
    private fun borderIndexAt(x: Int): Int {
        var edge = 0
        for (c in 0 until table.columnCount) {
            edge += table.columnModel.getColumn(c).width
            if (kotlin.math.abs(edge - x) <= JBUI.scale(4)) return c
        }
        return -1
    }

    private fun fitBorderAt(x: Int) {
        var edge = 0
        for (c in 0 until table.columnCount) {
            edge += table.columnModel.getColumn(c).width
            if (kotlin.math.abs(edge - x) <= JBUI.scale(4)) {
                val w = ColumnWidths.fit(listOf(table.getColumnName(c)), rows().map { listOf(it[c]) }, { cellWidth(table, c, it) }, min(), cap(), 0, header = { headerWidth(table, c) }).single()
                applying = true
                try { table.columnModel.getColumn(c).also { it.preferredWidth = w; it.width = w } } finally { applying = false }
                person()
                return
            }
        }
    }

    companion object {
        const val BORDER_TIP = "<html>⇔ Drag to resize · double-click to fit<br><font color=gray>Right-click a header: Fit all columns</font></html>"

        /**
         * The width a cell of column [column] asks for with [text]: as its own renderer draws it, in its font and with its insets
         * (the IDE replaces a table's font by a look-and-feel update, the renderers keep theirs), plus the gap between columns.
         */
        fun cellWidth(table: JTable, column: Int, text: String): Int {
            val probe = if (table.rowCount > 0 && table.columnCount > column) table.prepareRenderer(table.getCellRenderer(0, column), 0, column) else null
            val font = probe?.font ?: table.font
            val insets = (probe as? javax.swing.JComponent)?.insets ?: java.awt.Insets(0, 0, 0, 0)
            return table.getFontMetrics(font).stringWidth(text) + insets.left + insets.right + table.intercellSpacing.width
        }

        /** The width column [column]'s header asks for, as the header renderer draws it (font, insets, sort icon). */
        fun headerWidth(table: JTable, column: Int): Int {
            val header = table.tableHeader
            val renderer = table.columnModel.getColumn(column).headerRenderer ?: header.defaultRenderer
            val comp = renderer.getTableCellRendererComponent(table, table.getColumnName(column), false, false, -1, column)
            return comp.preferredSize.width + table.intercellSpacing.width
        }
        fun min() = JBUI.scale(60)
        fun cap() = JBUI.scale(360)
    }
}
