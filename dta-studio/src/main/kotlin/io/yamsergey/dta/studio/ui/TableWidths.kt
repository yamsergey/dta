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
 * the widest column takes the rest of the window); a table nobody dragged follows its window, wider or narrower. The person's widths
 * (a drag, a double-click on a border, "Fit all columns" in the header menu) are kept for the session per [key] (store and table)
 * and put back after the next page, an edit or opening the table again. The table never shrinks columns to fit: it scrolls sideways.
 */
class TableWidths(
    private val table: MonoTable,
    /** The column that takes what is left of the window and no more (ColumnWidths.fit's rest). */
    private val rest: Int? = null,
    /** The column that gives way in a narrow window (ColumnWidths.fit's yields). */
    private val yields: Int? = null,
    private val rows: () -> List<List<String>>,
) {
    /** Widths the person set. Computed widths are not kept: they follow the content. */
    private class Kept(val headers: List<String>, var widths: List<Int>)

    private val kept = HashMap<String, Kept>()
    private var key: String? = null
    private var applying = false
    private var viewportAtFit = -1

    init {
        table.autoResizeMode = JTable.AUTO_RESIZE_OFF
        table.onLayout = { refit() }
        // D-406: a table wider than its window is not laid out again when the window narrows: the window's own width is watched.
        val narrowed = javax.swing.event.ChangeListener { refit() }
        var watched: JViewport? = null
        fun watch() {
            val port = table.parent as? JViewport
            if (port === watched) return
            watched?.removeChangeListener(narrowed)
            watched = port
            port?.addChangeListener(narrowed)
        }
        table.addHierarchyListener { if (it.changeFlags and java.awt.event.HierarchyEvent.PARENT_CHANGED.toLong() != 0L) watch() }
        watch()
        val header = table.tableHeader
        header.componentPopupMenu = JPopupMenu().apply { add(JMenuItem("Fit all columns").apply { addActionListener { fitAll() } }) }
        // The mockup's hover on a border: how to resize it and where Fit all columns is. Elsewhere in the header: no tip.
        // The tip is a function of the point, asked at every move: a column border gets it, nowhere else does.
        table.headerTip = { e -> if (borderIndexAt(e.x) >= 0) BORDER_TIP else null }
        // A double-click on a border runs the header's pack: this fit stands in for it (one fit, at the real metrics).
        table.columnPack = ::fitColumn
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

    private fun fit() { set(ColumnWidths.fit(headers(), rows(), { cellWidth(table, 0, it) }, min(), cap(), viewport(), header = { headerWidth(table, it) }, rest = rest, yields = yields)) }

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

    /** A table nobody dragged follows its window: fitted again when the window is another width (its layout or the window says so). */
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

    /**
     * Column [c] as wide as its header and cells at the renderers' real metrics, within the minimum and the cap; the room that it
     * leaves (or needs) goes to the column whose cells are widest, so the table still fills its window. The person's choice: kept.
     */
    private fun fitColumn(c: Int) {
        if (c !in 0 until table.columnCount) return
        val cells = rows()
        val own = ColumnWidths.fit(listOf(table.getColumnName(c)), cells.map { listOf(it[c]) }, { cellWidth(table, c, it) }, min(), cap(), 0, header = { headerWidth(table, c) }).single()
        val widths = (0 until table.columnCount).map { table.columnModel.getColumn(it).width }.toMutableList()
        widths[c] = own
        val spare = viewport() - widths.sum()
        if (spare > 0) {
            val widest = widths.indices.maxByOrNull { k -> cells.maxOfOrNull { cellWidth(table, k, it[k]) } ?: headerWidth(table, k) }!!
            widths[widest] += spare
        }
        set(widths)
        person()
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
