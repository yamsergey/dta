package io.yamsergey.dta.sidecar.ui.rules

import android.app.AlertDialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.Toast
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * The Rules screen (feature 081, US3): every rule of the app with its switch and hit count, "Turn all off", and "New
 * rule". Rules made in Android Studio are listed too. When the app is not running they are shown and nothing can be
 * changed; the note says so. The list follows what the app pushes.
 */
class RulesScreen(
    private val context: Context,
    private val session: SidecarSession,
    private val rules: RulesModel,
    private val appRunning: () -> Boolean,
    private val onClose: () -> Unit,
) {
    private val ui = Ui(context)
    private val subtitle = ui.label("", 12f, ui.muted)
    private val note = ui.note("")
    private val problem = ui.label("", 12.5f, ui.error)
    private val list = LinearLayout(context)
    private val empty = ui.label("No rules yet. Add one from a request (Add rule), or with New rule.", 14f, ui.muted)
    private val actions = LinearLayout(context)

    val view: View = FrameLayout(context).apply {
        setBackgroundColor(ui.color(io.yamsergey.dta.sidecar.R.color.dta_sidecar_background))
        isClickable = true
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ui.dp(8), ui.dp(8), ui.dp(12), ui.dp(4))
                addView(ui.label("←", 22f, ui.muted).apply { gravity = Gravity.CENTER; contentDescription = "Back"; isClickable = true; setOnClickListener { onClose() } }, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
                addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(ui.label("Rules", 18f, ui.text, bold = true)); addView(subtitle) },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }, ui.matchWidth())
            note.visibility = View.GONE
            addView(note, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(6)) })
            list.orientation = LinearLayout.VERTICAL
            addView(ScrollView(context).apply {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(list)
                    addView(empty.apply { setPadding(ui.dp(16), ui.dp(24), ui.dp(16), ui.dp(8)); visibility = View.GONE })
                    addView(problem.apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), 0); visibility = View.GONE })
                    actions.orientation = LinearLayout.HORIZONTAL
                    actions.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), 0)
                    addView(actions)
                    addView(ui.label("Rules stay until turned off, also across app restarts. Rules from Android Studio are listed here too.", 12f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(88)) })
                })
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(ui.button("＋ New rule", tonal = true) { newRule() }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(52), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, ui.dp(16), ui.dp(18)) })
    }

    /** Draws the model's state; called on the main thread. */
    fun render() {
        val s = rules.state
        val on = s.rows.count { it.enabled }
        subtitle.text = "$on on · ${session.appLabel} ${if (appRunning()) "running" else "not running"}"
        note.text = s.note.orEmpty()
        note.visibility = if (s.note == null) View.GONE else View.VISIBLE
        problem.text = s.error.orEmpty()
        problem.visibility = if (s.error == null) View.GONE else View.VISIBLE
        empty.visibility = if (s.loaded && s.rows.isEmpty()) View.VISIBLE else View.GONE
        list.removeAllViews()
        s.rows.forEach { row ->
            list.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(ui.label(row.title, 15f, if (row.enabled) ui.text else ui.muted, bold = true))
                    addView(ui.label(row.detail, 12f, ui.muted, mono = true, lines = 2))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(Switch(context).apply {
                    isChecked = row.enabled
                    isEnabled = !s.readOnly
                    contentDescription = row.title
                    setOnClickListener { change { rules.setEnabled(row.id, isChecked) } }
                })
                setOnLongClickListener { confirmRemove(row); true }
            })
            list.addView(ui.divider())
        }
        actions.removeAllViews()
        if (s.rows.any { it.enabled }) actions.addView(ui.button("Turn all off", tonal = true) { change { rules.turnAllOff() } })
    }

    /** Runs a change off the main thread and states what the app refused. */
    private fun change(block: () -> String?) {
        session.worker.execute {
            val refused = block()
            session.runOnMain {
                if (refused != null) Toast.makeText(context, refused, Toast.LENGTH_LONG).show()
                render()
            }
        }
    }

    private fun confirmRemove(row: RulesModel.Row) {
        if (rules.state.readOnly) { Toast.makeText(context, rules.state.note, Toast.LENGTH_LONG).show(); return }
        AlertDialog.Builder(context).setTitle("Remove ${row.title}?").setMessage(row.detail)
            .setPositiveButton("Remove") { _, _ -> change { rules.remove(row.id) } }
            .setNegativeButton("Keep", null).show()
    }

    private fun newRule() {
        AddRuleSheet(context, session, rules, AddRuleModel.blank(socket = false), from = null) { render() }.show()
    }
}
