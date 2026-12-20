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
    private class Kept(val headers: List<String>, var widths: List<Int>, var auto: Boolean)

    private val kept = HashMap<String, Kept>()
    private var key: String? = null
    private var applying = false
    private var viewportAtFit = -1

    init {
        table.autoResizeMode = JTable.AUTO_RESIZE_OFF
        table.onLayout = { refit() }
        val header = table.tableHeader
        header.componentPopupMenu = JPopupMenu().apply { add(JMenuItem("Fit all columns").apply { addActionListener { fitAll() } }) }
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
        if (k != null && k.headers == headers) set(k.widths) else fit(auto = true)
        viewportAtFit = viewport()
    }

    /** "Fit all columns": the content widths again, for the window as it is. */
    fun fitAll() { if (key != null) { fit(auto = true); viewportAtFit = viewport() } }

    private fun headers() = (0 until table.columnCount).map { table.getColumnName(it) }
    private fun viewport(): Int = (table.parent as? JViewport)?.width ?: 0

    private fun measure(text: String) = table.getFontMetrics(table.font).stringWidth(text) + pad()

    private fun fit(auto: Boolean) {
        val k = key ?: return
        val widths = ColumnWidths.fit(headers(), rows(), ::measure, min(), cap(), viewport())
        set(widths)
        kept[k] = Kept(headers(), widths, auto)
    }

    private fun set(widths: List<Int>) {
        if (widths.size != table.columnCount) return
        applying = true
        try {
            widths.forEachIndexed { i, w -> table.columnModel.getColumn(i).also { it.preferredWidth = w; it.width = w } }
        } finally { applying = false }
    }

    private fun person() {
        val k = key?.let { kept[it] } ?: return
        k.widths = (0 until table.columnCount).map { table.columnModel.getColumn(it).width }
        k.auto = false
    }

    /** A table nobody dragged follows its window: fitted again when the window is another width. */
    private fun refit() {
        val k = key?.let { kept[it] } ?: return
        if (!k.auto || k.headers != headers() || viewport() == viewportAtFit) return
        fit(auto = true)
        viewportAtFit = viewport()
    }

    /** A double-click on the border right of a column: that column as wide as its content, within the minimum and the cap. */
    private fun fitBorderAt(x: Int) {
        var edge = 0
        for (c in 0 until table.columnCount) {
            edge += table.columnModel.getColumn(c).width
            if (kotlin.math.abs(edge - x) <= JBUI.scale(4)) {
                val w = ColumnWidths.fit(listOf(table.getColumnName(c)), rows().map { listOf(it[c]) }, ::measure, min(), cap(), 0).single()
                applying = true
                try { table.columnModel.getColumn(c).also { it.preferredWidth = w; it.width = w } } finally { applying = false }
                person()
                return
            }
        }
    }

    companion object {
        /** The padding around a cell's text, in the width a column asks for. */
        fun pad() = JBUI.scale(20)
        fun min() = JBUI.scale(60)
        fun cap() = JBUI.scale(360)
    }
}
