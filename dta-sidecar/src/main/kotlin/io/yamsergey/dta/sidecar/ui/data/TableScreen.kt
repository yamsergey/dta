package io.yamsergey.dta.sidecar.ui.data

import io.yamsergey.dta.sidecar.ui.Redraw
import io.yamsergey.dta.sidecar.ui.layOutNow
import android.content.Context
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * One table: its rows as cards on a phone and as a table with columns when there is room (the two-pane width). A tap on
 * a row opens [RowSheet]; the page is read again after a change; "Show more" reads the next page.
 */
class TableScreen(private val context: Context, private val session: SidecarSession, store: String, table: String, private val widthDp: Int) {
    private val ui = Ui(context)
    private val redraw = Redraw { view.layOutNow() }
    private val model = TableModel(session.data, store, table, session.appLabel)
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val view = ScrollView(context).apply { addView(column) }

    private var sheet: RowSheet? = null

    /** The row sheet that is open, for the screen built after this one; [close] takes it off this one. */
    fun keep(): RowSheet.Kept? = sheet?.keep()
    fun close() { sheet?.close() }
    fun reopen(kept: RowSheet.Kept) = openRow(kept.row, kept)

    init { model.onChange = { session.runOnMain { render() } } }

    fun load() { session.worker.execute { model.load() } }

    private fun render() {
        val s = model.state
        redraw.of(s.shape) { build(s) }
    }

    private fun build(s: TableModel.State) {
        column.removeAllViews()
        column.addView(ui.label(s.count, 12f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(4)) })
        s.error?.let { column.addView(ui.label(it, 13f, ui.error).apply { setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(4)) }) }
        s.readOnlyReason?.let { column.addView(ui.note(it), margins()) }
        if (TableModel.asColumns(widthDp)) columns(s) else cards(s)
        if (s.hasMore) column.addView(ui.button("Show more", tonal = true) { session.worker.execute { model.loadMore() } }, margins())
    }

    private fun cards(s: TableModel.State) {
        s.rows.forEach { row ->
            column.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = ui.pressable(ui.surface, 12)
                setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
                isClickable = true
                row.cells.forEach { c ->
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(ui.label(c.column, 12.5f, ui.muted), LinearLayout.LayoutParams(ui.dp(96), ViewGroup.LayoutParams.WRAP_CONTENT))
                        addView(ui.label(cellText(c), 12.5f, if (c.isNull) ui.muted else ui.text, mono = true, lines = 3), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    })
                }
                setOnClickListener { openRow(row) }
            }, margins())
        }
    }

    private fun columns(s: TableModel.State) {
        val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        fun line(cells: List<String>, header: Boolean, onClick: (() -> Unit)?) = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6))
            if (header) setBackgroundColor(ui.surface2)
            cells.forEach { addView(ui.label(it, 12.5f, if (header) ui.muted else ui.text, mono = true, bold = header, lines = 2), LinearLayout.LayoutParams(ui.dp(COLUMN_DP), ViewGroup.LayoutParams.WRAP_CONTENT)) }
            if (onClick != null) { isClickable = true; setOnClickListener { onClick() } }
        }
        grid.addView(line(s.columns, true, null))
        s.rows.forEach { row -> grid.addView(line(row.cells.map(::cellText), false) { openRow(row) }) }
        column.addView(HorizontalScrollView(context).apply { addView(grid) })
    }

    private fun cellText(c: TableModel.CellView) = c.text.take(200) + (c.date?.let { "  · $it" } ?: "")

    private fun margins() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4)) }

    private companion object { const val COLUMN_DP = 150 }

    /** The sheet (and the edit sheets it opens) shows the row as it is now. */
    private fun openRow(row: TableModel.Row, kept: RowSheet.Kept? = null) {
        session.worker.execute {
            val now = model.fresh(row) ?: return@execute
            session.runOnMain { RowSheet(context, session, ui, model, now, session.worker).also { sheet = it }.show(kept) }
        }
    }
}
