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
    private var model: JsonViewModel,
    private val onMore: (JsonViewModel, DataNode) -> Unit,
    /** Rows that can be changed get a pencil (a ViewModel's state); null: none. */
    private val editable: ((DataNode) -> Boolean)? = null,
    private val onEdit: ((DataNode) -> Unit)? = null,
    private val onReadMore: (Any) -> Unit = {},
) : BaseAdapter() {
    private var rows = model.treeRows()

    fun refresh() {
        rows = model.treeRows()
        notifyDataSetChanged()
    }

    /** The same value with more of it read, in place: the list keeps where it is scrolled. */
    fun update(next: JsonViewModel) {
        model = next
        refresh()
    }

    override fun getViewTypeCount() = 2
    override fun getItemViewType(position: Int) = if (rows[position].more == null) 0 else 1

    override fun getCount() = rows.size
    override fun getItem(position: Int) = rows[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val row = rows[position]
        row.more?.let { return ((convertView as? MoreRow) ?: MoreRow()).also { view -> view.bind(row.depth, it) } }
        val view = (convertView as? Row) ?: Row()
        view.bind(row)
        return view
    }

    /** The end of a cut list: how much is shown and left, and the button that reads on. */
    private inner class MoreRow : LinearLayout(context) {
        private val text = ui.label("", 13f, ui.muted)
        private var moreId: Any? = null
        private val action = ui.textButton("") { moreId?.let(onReadMore) }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ui.dp(48)
            addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(action, LayoutParams(LayoutParams.WRAP_CONTENT, ui.dp(40)))
        }

        fun bind(depth: Int, more: JsonViewModel.More) {
            moreId = more.id
            setPadding(ui.dp(14 * depth + 28), 0, ui.dp(4), 0)
            text.text = more.text
            action.visibility = if (more.action == null) View.GONE else View.VISIBLE
            action.text = more.action.orEmpty()
        }
    }

    /** The row whose node was last touched stays marked (the accent container and a 4 dp accent bar). */
    private var selectedPath: String? = null

    private inner class Row : LinearLayout(context) {
        private val bar = View(context)
        private val glyph = android.widget.ImageView(context).apply { scaleType = android.widget.ImageView.ScaleType.CENTER }
        private val key = ui.label("", 14f, ui.key, mono = true)
        private val value = ui.label("", 14f, ui.text, mono = true, lines = 1)
        private val edit = android.widget.ImageView(context).apply {
            setImageDrawable(ui.icon(io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_edit, ui.muted)); scaleType = android.widget.ImageView.ScaleType.CENTER
            contentDescription = "Edit"; isClickable = true; background = ui.pressable(0, 24)
        }
        private val more = android.widget.ImageView(context).apply {
            setImageDrawable(ui.icon(io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_more, ui.muted)); scaleType = android.widget.ImageView.ScaleType.CENTER
            contentDescription = "Copy"; isClickable = true; background = ui.pressable(0, 24)
        }
        private var node: DataNode? = null

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ui.dp(48)
            addView(bar, LayoutParams(ui.dp(4), ui.dp(40)))
            addView(glyph, LayoutParams(ui.dp(24), ui.dp(40)))
            addView(key, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { rightMargin = ui.dp(8) })
            addView(value, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(edit, LayoutParams(ui.dp(48), ui.dp(48)))
            addView(more, LayoutParams(ui.dp(48), ui.dp(48)))
            edit.setOnClickListener { node?.let { n -> selectedPath = n.path; notifyDataSetChanged(); onEdit?.invoke(n) } }
            more.setOnClickListener { node?.let { n -> selectedPath = n.path; notifyDataSetChanged(); onMore(model, n) } }
            setOnClickListener { node?.let { n -> selectedPath = n.path; if (n.opens) model.toggle(n.path); refresh() } }
        }

        fun bind(row: JsonViewModel.TreeRow) {
            node = row.node
            val selected = row.node.path == selectedPath
            edit.visibility = if (editable?.invoke(row.node) == true) android.view.View.VISIBLE else android.view.View.GONE
            setPadding(ui.dp(14 * row.depth), 0, ui.dp(4), 0)
            bar.setBackgroundColor(if (selected) ui.accent else 0)
            background = ui.pressable(if (selected) ui.container else 0, 0)
            if (row.node.opens) glyph.setImageDrawable(ui.icon(if (row.expanded) io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_drop_down else io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_drop_right, ui.muted)) else glyph.setImageDrawable(null)
            key.text = row.node.key
            value.text = model.summary(row.node)
            value.setTextColor(when (row.node.kind) {
                NodeKind.STRING -> ui.string
                NodeKind.NUMBER -> ui.number
                NodeKind.BOOLEAN -> ui.literal
                NodeKind.NULL -> ui.muted
                else -> ui.muted
            })
        }
    }
}
