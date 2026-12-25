package io.yamsergey.dta.sidecar.ui.json

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import io.yamsergey.dta.present.network.DataNode
import io.yamsergey.dta.present.network.NodeKind
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * The tree's rows, recycled by the ListView: a ▾/▸ for what opens, the key, the count or value on one line, and ⋯ for
 * Copy value and Copy path. A tap on a row opens or closes it.
 */
class JsonTreeAdapter(
    private val context: Context,
    private val ui: Ui,
    private val model: JsonViewModel,
    private val onMore: (DataNode) -> Unit,
    /** Rows that can be changed get a pencil (a ViewModel's state); null: none. */
    private val editable: ((DataNode) -> Boolean)? = null,
    private val onEdit: ((DataNode) -> Unit)? = null,
) : BaseAdapter() {
    private var rows = model.treeRows()

    fun refresh() {
        rows = model.treeRows()
        notifyDataSetChanged()
    }

    override fun getCount() = rows.size
    override fun getItem(position: Int) = rows[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val row = rows[position]
        val view = (convertView as? Row) ?: Row()
        view.bind(row)
        return view
    }

    private inner class Row : LinearLayout(context) {
        private val glyph = ui.label("", 12.5f, ui.muted, mono = true).apply { gravity = Gravity.CENTER }
        private val key = ui.label("", 12.5f, ui.key, mono = true)
        private val value = ui.label("", 12.5f, ui.text, mono = true, lines = 1)
        private val edit = ui.label("✎", 15f, ui.muted).apply { gravity = Gravity.CENTER; contentDescription = "Edit"; isClickable = true }
        private val more = ui.label("⋯", 16f, ui.muted).apply { gravity = Gravity.CENTER; contentDescription = "Copy"; isClickable = true }
        private var node: DataNode? = null

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ui.dp(34)
            addView(glyph, LayoutParams(ui.dp(18), LayoutParams.WRAP_CONTENT))
            addView(key, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { rightMargin = ui.dp(8) })
            addView(value, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(edit, LayoutParams(ui.dp(36), ui.dp(34)))
            addView(more, LayoutParams(ui.dp(36), ui.dp(34)))
            edit.setOnClickListener { node?.let { n -> onEdit?.invoke(n) } }
            more.setOnClickListener { node?.let(onMore) }
            setOnClickListener { node?.takeIf { it.container }?.let { model.toggle(it.path); refresh() } }
        }

        fun bind(row: JsonViewModel.TreeRow) {
            node = row.node
            edit.visibility = if (editable?.invoke(row.node) == true) android.view.View.VISIBLE else android.view.View.GONE
            setPadding(ui.dp(8 + 14 * row.depth), 0, ui.dp(4), 0)
            glyph.text = if (row.node.container) (if (row.expanded) "▾" else "▸") else ""
            key.text = row.node.key
            value.text = row.node.summary
            value.setTextColor(when (row.node.kind) {
                NodeKind.STRING -> ui.string
                NodeKind.NUMBER -> ui.number
                NodeKind.BOOLEAN -> ui.key
                NodeKind.NULL -> ui.muted
                else -> ui.muted
            })
        }
    }
}
