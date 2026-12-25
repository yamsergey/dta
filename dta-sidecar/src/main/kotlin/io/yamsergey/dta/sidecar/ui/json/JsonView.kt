package io.yamsergey.dta.sidecar.ui.json

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import io.yamsergey.dta.sidecar.settings.JsonMode
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * A JSON value with its three modes (feature 081, FR-020): the mode switch on top (only the modes the value has),
 * then Formatted text, the Tree or the Graph. Tree and Graph sit in a viewport of their own so a long value scrolls
 * (and pans) inside the entry's page.
 */
class JsonView(
    private val context: Context,
    private val model: JsonViewModel,
    /** A screen of its own (a ViewModel's state): Tree and Graph fill the height instead of a viewport inside a page. */
    private val fill: Boolean = false,
    /** Tree rows with a pencil (a ViewModel's simple values), as [JsonTreeAdapter] takes them. */
    private val editable: (io.yamsergey.dta.present.network.DataNode) -> Boolean = { false },
    private val onEdit: (io.yamsergey.dta.present.network.DataNode) -> Unit = {},
) : LinearLayout(context) {
    private val ui = Ui(context)
    private val stage = FrameLayout(context)
    private val actions = LinearLayout(context)
    private val modeBar = LinearLayout(context)
    private var tree: JsonTreeAdapter? = null
    private var graph: JsonGraphView? = null
    private val note = ui.label("", 12f, ui.muted)

    init {
        orientation = VERTICAL
        if (model.modes.size > 1) addView(modeBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        actions.orientation = HORIZONTAL
        addView(actions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        note.visibility = View.GONE
        addView(note, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(stage, if (fill) LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f) else LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        show()
    }

    private fun show() {
        renderModeBar()
        stage.removeAllViews()
        actions.removeAllViews()
        note.visibility = View.GONE
        tree = null
        graph = null
        when (model.mode) {
            JsonMode.FORMATTED -> {
                val text = ui.label(highlight(model.formatted), 12.5f, ui.text, mono = true).apply { setTextIsSelectable(true) }
                if (fill) stage.addView(android.widget.ScrollView(context).apply { addView(text) }) else stage.addView(text)
            }
            JsonMode.TREE -> {
                actions.addView(ui.button("Expand all", tonal = true) { model.expandAll(); tree?.refresh() }, small())
                actions.addView(ui.button("Collapse all", tonal = true) { model.collapseAll(); tree?.refresh() }, small())
                val adapter = JsonTreeAdapter(context, ui, model, onMore = { node -> NodeSheet(context, ui, model, node).show() }, editable = editable, onEdit = onEdit)
                tree = adapter
                val list = ListView(context).apply { this.adapter = adapter; divider = null }
                stage.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, viewport()))
                list.setOnTouchListener { v, _ -> v.parent.requestDisallowInterceptTouchEvent(true); false }
            }
            JsonMode.GRAPH -> {
                val g = JsonGraphView(context, ui, model) { why -> note.text = why; note.visibility = if (why.isEmpty()) View.GONE else View.VISIBLE }
                graph = g
                actions.addView(ui.button("Expand all", tonal = true) { g.expandAll() }, small())
                actions.addView(ui.button("Fit", tonal = true) { g.fit() }, small())
                stage.addView(g, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, viewport()))
            }
        }
    }

    private fun small() = LayoutParams(LayoutParams.WRAP_CONTENT, ui.dp(36)).apply { rightMargin = ui.dp(8); topMargin = ui.dp(6); bottomMargin = ui.dp(6) }

    private fun viewport(): Int = if (fill) ViewGroup.LayoutParams.MATCH_PARENT else minOf((context.resources.displayMetrics.heightPixels * 0.5f).toInt(), ui.dp(460))

    private fun renderModeBar() {
        modeBar.removeAllViews()
        modeBar.orientation = HORIZONTAL
        model.modes.forEach { m ->
            modeBar.addView(ui.chip(m.wire.replaceFirstChar { it.uppercase() }, m == model.mode) { model.select(m); show() },
                LayoutParams(LayoutParams.WRAP_CONTENT, ui.dp(28)).apply { rightMargin = ui.dp(6); bottomMargin = ui.dp(4) })
        }
    }

    /** Keys, strings, numbers and literals in their colours; a very long text stays plain. */
    private fun highlight(text: String): CharSequence {
        if (text.length > HIGHLIGHT_LIMIT) return text
        val out = SpannableStringBuilder(text)
        TOKEN.findAll(text).forEach { m ->
            val color = when {
                m.groups[1] != null -> ui.key
                m.groups[2] != null -> ui.string
                m.groups[3] != null -> ui.number
                else -> ui.muted
            }
            val range = (m.groups[1] ?: m.groups[2] ?: m.groups[3] ?: m.groups[4])!!.range
            out.setSpan(ForegroundColorSpan(color), range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return out
    }

    companion object {
        private const val HIGHLIGHT_LIMIT = 64 * 1024
        // 1 key, 2 string value, 3 number, 4 true/false/null
        private val TOKEN = Regex("""("(?:[^"\\\n]|\\.)*")(?=\s*:)|("(?:[^"\\\n]|\\.)*")|(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)|\b(true|false|null)\b""")
    }
}
