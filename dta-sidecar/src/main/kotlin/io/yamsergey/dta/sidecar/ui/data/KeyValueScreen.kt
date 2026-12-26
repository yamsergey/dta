package io.yamsergey.dta.sidecar.ui.data

import android.content.Context
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui

/** The keys of one preferences store: key, type and value; a tap on an editable key opens [EditValueSheet]. */
class KeyValueScreen(private val context: Context, private val session: SidecarSession, store: String) {
    private val ui = Ui(context)
    private val model = KeyValueModel(session.data, store)
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val view = ScrollView(context).apply { addView(column) }

    init { model.onChange = { session.runOnMain { render() } } }

    fun load() { session.worker.execute { model.load() } }

    private fun render() {
        val s = model.state
        column.removeAllViews()
        s.error?.let { column.addView(ui.label(it, 13f, ui.error).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }) }
        if (s.readOnly) column.addView(ui.note("The app isn't running: shown from its files, changes need the app running."), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4)) })
        if (s.loaded && s.rows.isEmpty() && s.error == null) column.addView(ui.label("No keys.", 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12)) })
        s.rows.forEach { r ->
            column.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = ui.dp(72)
                if (r.editable) background = ui.pressable(0, 0)
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(ui.label(r.key, 16f, ui.text))
                    addView(ui.label("${r.type} · ${r.display}", 14f, ui.muted, mono = true, lines = 3))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (r.editable) addView(android.widget.ImageView(context).apply { setImageDrawable(ui.icon(io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_edit, ui.muted)); contentDescription = "Edit ${r.key}" }, LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)))
                if (r.editable) setOnClickListener { edit(r.key) }
            })
        }
    }

    /** The sheet opens with the value read now, so saving it unchanged cannot write back one the store no longer holds. */
    private fun edit(key: String) {
        session.worker.execute {
            val now = model.fresh(key) ?: return@execute
            session.runOnMain { EditValueSheet(context, ui, now.key, now.type, now.editText) { text, done -> save(now.key, text, done) }.show() }
        }
    }

    /** Saves on the worker; the sheet is told the failure or closes. */
    private fun save(key: String, text: String, done: (String?) -> Unit) {
        session.worker.execute {
            val error = try { model.save(key, text); null } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
            session.runOnMain { done(error) }
        }
    }
}
