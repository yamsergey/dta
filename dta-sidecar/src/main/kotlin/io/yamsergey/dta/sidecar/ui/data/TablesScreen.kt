package io.yamsergey.dta.sidecar.ui.data

import io.yamsergey.dta.sidecar.ui.Redraw
import io.yamsergey.dta.sidecar.ui.layOutNow
import android.content.Context
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui

/** The tables of one database with their row counts; a tap opens [TableScreen]. */
class TablesScreen(private val context: Context, private val session: SidecarSession, store: String, private val open: (String) -> Unit) {
    private val ui = Ui(context)
    private val redraw = Redraw { view.layOutNow() }
    private val model = TablesModel(session.data, store, session.appLabel)
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val view = ScrollView(context).apply { addView(column) }

    fun load() {
        session.worker.execute { model.load(); session.runOnMain { render() } }
    }

    private fun render() {
        val s = model.state
        redraw.of(s.shape) { build(s) }
    }

    private fun build(s: TablesModel.State) {
        column.removeAllViews()
        s.note?.let { column.addView(ui.note(it), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4)) }) }
        s.error?.let { column.addView(ui.label(it, 13f, ui.error).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }) }
        if (s.loaded && s.tables.isEmpty() && s.error == null) column.addView(ui.label("No tables.", 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12)) })
        s.tables.forEach { t ->
            column.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
                minimumHeight = ui.dp(72)
                gravity = android.view.Gravity.CENTER_VERTICAL
                background = ui.pressable(0, 0)
                addView(ui.label(t.name, 16f, ui.text))
                addView(ui.label(t.subtitle, 14f, ui.muted))
                setOnClickListener { open(t.name) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }
}
