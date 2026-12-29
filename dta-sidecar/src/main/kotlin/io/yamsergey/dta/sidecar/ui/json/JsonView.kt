package io.yamsergey.dta.sidecar.ui.json

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.yamsergey.dta.sidecar.settings.JsonMode
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * A JSON value with its three modes (feature 081, FR-020): the mode switch on top (only the modes the value has),
 * then Formatted text, the Tree or the Graph. Tree and Graph sit in a viewport of their own so a long value scrolls
 * (and pans) inside the entry's page.
 */
class JsonView(
    private val context: Context,
    model: JsonViewModel,
    /** A screen of its own (a ViewModel's state): Tree and Graph fill the height instead of a viewport inside a page. */
    private val fill: Boolean = false,
    /** Tree rows with a pencil (a ViewModel's simple values), as [JsonTreeAdapter] takes them. */
    private val editable: (io.yamsergey.dta.present.network.DataNode) -> Boolean = { false },
    private val onEdit: (io.yamsergey.dta.present.network.DataNode) -> Unit = {},
    /** Reads on in a cut list ([JsonViewModel.More.id]). */
    private val onReadMore: (Any) -> Unit = {},
) : LinearLayout(context) {
    private var model = model
    private var scroll: android.widget.ScrollView? = null
    private val ui = Ui(context)
    private val stage = FrameLayout(context)
    private val actions = LinearLayout(context)
    private val modeBar = LinearLayout(context)
    private var tree: JsonTreeAdapter? = null
    private var formatted: android.widget.TextView? = null
    private val cut = CutLine(context, ui) { onReadMore(it) }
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

    /** Where the value is scrolled to in Tree or Formatted: the first row and its offset, or the pixels. */
    fun position(): Pair<Int, Int> {
        val list = stage.getChildAt(0) as? android.widget.ListView ?: return 0 to (scroll?.scrollY ?: 0)
        return list.firstVisiblePosition to (list.getChildAt(0)?.top ?: 0)
    }

    fun scrollTo(position: Pair<Int, Int>) {
        (stage.getChildAt(0) as? android.widget.ListView)?.setSelectionFromTop(position.first, position.second)
            ?: scroll?.let { s -> s.post { s.scrollTo(0, position.second) } }
    }

    /** More of the same value was read, or it was read again ([reread]): what is open and where the person is stay. */
    fun update(next: JsonViewModel, reread: Boolean = false) {
        if (next === model) return
        if (reread) next.adoptReread(model) else next.adopt(model)
        val modes = model.modes
        model = next
        val list = tree
        if (model.mode == JsonMode.TREE && list != null) {
            list.update(next)
            (stage.getChildAt(0) as? TreeListView)?.settle()
            return
        }
        graph?.takeIf { model.mode == JsonMode.GRAPH }?.let { return it.update(next) }
        if (model.mode == JsonMode.FORMATTED && formatted != null && model.modes == modes) return reformat()
        show()
    }

    /** Another read of a value shown formatted: the same views say it, so they stay under a finger and where it is scrolled (D-400). */
    private fun reformat() {
        formatted?.text = highlight(model.formatted)
        val m = model.mores.firstOrNull()
        cut.visibility = if (m == null) View.GONE else View.VISIBLE
        if (m != null) cut.bind(m, m.above)
    }

    private fun show() {
        scroll = null
        renderModeBar()
        stage.removeAllViews()
        actions.removeAllViews()
        note.visibility = View.GONE
        tree = null
        graph = null
        formatted = null
        when (model.mode) {
            JsonMode.FORMATTED -> {
                val text = ui.label("", 12.5f, ui.text, mono = true).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }.apply { setTextIsSelectable(true) }
                // The cut is said above the text too: its line is at the list's end, far down.
                actions.addView(cut, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = ui.dp(16); gravity = android.view.Gravity.CENTER_VERTICAL })
                formatted = text
                reformat()
                if (fill) stage.addView(android.widget.ScrollView(context).apply { addView(text); scroll = this }) else stage.addView(text)
            }
            JsonMode.TREE -> {
                actions.addView(ui.textButton("Expand all") { model.expandAll(); tree?.refresh() }, small())
                actions.addView(ui.textButton("Collapse all") { model.collapseAll(); tree?.refresh() }, small())
                val adapter = JsonTreeAdapter(context, ui, model, onMore = { m, node -> NodeSheet(context, ui, m, node).show() }, editable = editable, onEdit = onEdit, onReadMore = onReadMore)
                tree = adapter
                val list = TreeListView(context).apply { this.adapter = adapter; divider = null }
                stage.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, viewport()))
            }
            JsonMode.GRAPH -> {
                val g = JsonGraphView(context, ui, model, onReadMore) { why -> note.text = why; note.visibility = if (why.isEmpty()) View.GONE else View.VISIBLE }
                graph = g
                actions.addView(ui.textButton("Expand all") { g.expandAll() }, small())
                actions.addView(ui.textButton("Collapse all") { g.collapseAll() }, small())
                actions.addView(ui.textButton("Fit") { g.fit() }, small())
                stage.addView(g, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, viewport()))
            }
        }
    }

    private fun small() = LayoutParams(LayoutParams.WRAP_CONTENT, ui.dp(40)).apply { leftMargin = ui.dp(4) }

    private fun viewport(): Int = if (fill) ViewGroup.LayoutParams.MATCH_PARENT else minOf((context.resources.displayMetrics.heightPixels * 0.5f).toInt(), ui.dp(460))

    private fun renderModeBar() {
        modeBar.removeAllViews()
        modeBar.orientation = HORIZONTAL
        val modes = model.modes
        // The modes are exclusive: a segmented button, the selected one filled with a check mark.
        modeBar.addView(ui.segmented(modes.map { it.wire.replaceFirstChar { c -> c.uppercase() } }, modes.indexOf(model.mode)) { i -> model.select(modes[i]); show() },
            LayoutParams(LayoutParams.MATCH_PARENT, ui.dp(40)).apply { setMargins(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) })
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
                else -> ui.literal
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
