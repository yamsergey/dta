package io.yamsergey.dta.sidecar.ui.vm

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import io.yamsergey.dta.present.network.NodeKind
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui
import io.yamsergey.dta.sidecar.ui.data.EditValueSheet
import io.yamsergey.dta.sidecar.ui.json.JsonTreeAdapter
import io.yamsergey.dta.sidecar.ui.json.NodeSheet

/** One ViewModel's state as a tree with the read time and ↻; a pencil on a value that can be set opens [EditValueSheet]. */
class StateScreen(private val context: Context, private val session: SidecarSession, id: String, name: String, private val onClose: () -> Unit) {
    private val ui = Ui(context)
    private val model = StateModel(session.runtime, id)
    private val title = ui.label(name, 16f, ui.text, bold = true, lines = 1)
    private val read = ui.label("", 12f, ui.muted)
    private val body = FrameLayout(context)
    private val problem = ui.label("", 12.5f, ui.error)
    private var adapter: JsonTreeAdapter? = null

    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
            addView(ui.label("←", 22f, ui.muted).apply { gravity = Gravity.CENTER; contentDescription = "Back"; isClickable = true; setOnClickListener { onClose() } }, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
            addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(read) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ui.label("↻", 20f, ui.muted).apply { gravity = Gravity.CENTER; contentDescription = "Read again"; isClickable = true; setOnClickListener { load() } }, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
        })
        addView(ui.divider())
        addView(problem.apply { setPadding(ui.dp(16), ui.dp(6), ui.dp(16), 0) })
        addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    init { model.onChange = { session.runOnMain { render() } } }

    fun load() { session.worker.execute { model.load() } }

    private fun render() {
        val s = model.state
        read.text = s.readAt.orEmpty()
        problem.text = s.error ?: s.needsApp.orEmpty()
        val json = s.json ?: return
        body.removeAllViews()
        val tree = JsonTreeAdapter(context, ui, json, { node -> NodeSheet(context, ui, json, node).show() },
            editable = { n -> n.kind != NodeKind.OBJECT && n.kind != NodeKind.ARRAY && model.whyNotEditable(n.path) == null },
            onEdit = { n -> edit(n.path, n.key, n.kind.name.lowercase(), n.copyValue) })
        adapter = tree
        body.addView(ListView(context).apply { adapter = tree; divider = null }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun edit(path: String, key: String, type: String, current: String) {
        EditValueSheet(context, ui, key, type, if (type == "null") "null" else current) { text, done ->
            session.worker.execute {
                val error = try { model.set(path, text); null } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                session.runOnMain { done(error) }
            }
        }.show()
    }
}
