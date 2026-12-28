package io.yamsergey.dta.sidecar.ui.rules

import android.app.AlertDialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.os.Build
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import io.yamsergey.dta.sidecar.ui.layOutNow
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.link.LinkState
import io.yamsergey.dta.sidecar.ui.Ui
import io.yamsergey.dta.sidecar.ui.kit.M3Switch
import io.yamsergey.dta.sidecar.ui.kit.fab

/**
 * What of the rows needs their views built again: everything a row shows or does but its hit count, which ends its detail
 * line and is put into the row in place. Built again under a finger, a row loses the press.
 */
internal fun rulesShape(rows: List<RulesModel.Row>, readOnly: Boolean): List<Any> =
    listOf<Any>(readOnly) + rows.map { listOf(it.id, it.title, it.detail.substringBeforeLast(" · "), it.enabled, it.isScript, it.degraded) }

/**
 * The Rules screen (feature 081, US3): every rule of the app with its switch and hit count, "Turn all off", and "New
 * rule". Rules made in Android Studio are listed too. When the app is not running they are shown and nothing can be
 * changed; the note says so. The list follows what the app pushes.
 */
class RulesScreen(
    private val context: Context,
    private val session: SidecarSession,
    private val rules: RulesModel,
    private val appState: () -> LinkState,
    private val onClose: () -> Unit,
    /** New rule: the sheet is its owner's, which keeps it across a rebuild. */
    private val onNewRule: () -> Unit,
) {
    private val ui = Ui(context)
    private val bar = io.yamsergey.dta.sidecar.ui.kit.TopAppBar(ui)
    private val note = ui.note("")
    private val problem = ui.label("", 12.5f, ui.error)
    private val list = LinearLayout(context)
    private val degraded = ui.label("", 12.5f, ui.warn)
    private val empty = ui.label("No rules yet. Add one from a request (Add rule), or with New rule.", 14f, ui.muted)
    private val actions = LinearLayout(context)
    /** The [rulesShape] of the rows on screen, and each row's detail line, by rule id. */
    private var drawn: List<Any>? = null
    private val details = HashMap<String, android.widget.TextView>()

    val view: View = FrameLayout(context).apply {
        setBackgroundColor(ui.color(io.yamsergey.dta.sidecar.R.color.dta_sidecar_background))
        isClickable = true
        // Focus lands here when the list under it gives it up; a key must not grey the whole screen.
        if (Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            bar.title("Rules")
            bar.onBack { onClose() }
            addView(bar.view, ui.matchWidth())
            note.visibility = View.GONE
            addView(note, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(6)) })
            degraded.visibility = View.GONE
            addView(degraded.apply { setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(4)) }, ui.matchWidth())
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
        addView(ui.fab("New rule", io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_add) { onNewRule() }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, ui.dp(16), ui.dp(16)) })
    }

    /** Draws the model's state; called on the main thread. */
    fun render() {
        val s = rules.state
        val on = s.rows.count { it.enabled }
        bar.title("Rules", "$on on · ${session.appLabel} ${rulesAppState(appState(), session.link.status.silent)}")
        val (readOnly, said) = rules.shown(appState(), session.link.status.silent)
        note.text = said.orEmpty()
        note.visibility = if (said == null) View.GONE else View.VISIBLE
        degraded.text = s.degraded.joinToString("\n")
        degraded.visibility = if (s.degraded.isEmpty()) View.GONE else View.VISIBLE
        problem.text = s.error.orEmpty()
        problem.visibility = if (s.error == null) View.GONE else View.VISIBLE
        empty.visibility = if (s.loaded && s.rows.isEmpty()) View.VISIBLE else View.GONE
        val shape = rulesShape(s.rows, readOnly)
        if (shape == drawn) {
            s.rows.forEach { details[it.id]?.text = it.detail }
            return
        }
        drawn = shape
        details.clear()
        list.removeAllViews()
        s.rows.forEach { row ->
            list.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
                minimumHeight = ui.dp(72)
                background = ui.pressable(0, 0)
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(ui.label(row.title, 16f, if (row.enabled) ui.text else ui.muted))
                    addView(ui.label(row.detail, 14f, ui.muted, lines = 2).also { details[row.id] = it })
                    if (row.degraded.isNotEmpty()) addView(ui.label(row.degraded.joinToString("\n"), 12.5f, ui.warn))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(M3Switch(context, ui).apply {
                    set(row.enabled)
                    isEnabled = !readOnly
                    alpha = if (readOnly) 0.5f else 1f
                    contentDescription = row.title
                    // Back to what is held: it moves when the app has made the change, together with the count in the title.
                    onChange { on -> set(row.enabled); change { rules.setEnabled(row.id, on) } }
                })
                if (!row.isScript) setOnLongClickListener { confirmRemove(rules.state.rows.firstOrNull { it.id == row.id } ?: row); true }
            })
            list.addView(ui.divider())
        }
        actions.removeAllViews()
        if (s.rows.any { it.enabled && !it.isScript }) actions.addView(ui.button("Turn all off", tonal = true) { change { rules.turnAllOff() } }.apply {
            isEnabled = !readOnly
            alpha = if (readOnly) 0.5f else 1f
        })
        view.layOutNow()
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
        ask(row)
    }

    private var question: Pair<RulesModel.Row, AlertDialog>? = null

    /** The "Remove?" question, also the one a screen before this one had open. */
    fun ask(row: RulesModel.Row) {
        val dialog = AlertDialog.Builder(context).setTitle("Remove ${row.title}?").setMessage(row.detail)
            .setPositiveButton("Remove") { _, _ -> change { rules.remove(row.id) } }
            .setNegativeButton("Keep", null).show()
        io.yamsergey.dta.sidecar.ui.kit.OpenDialogs.add(dialog)
        question = row to dialog
    }

    /** The rule asked about while the question is open. */
    fun asking(): RulesModel.Row? = question?.takeIf { it.second.isShowing }?.first

    fun closeQuestion() { question?.second?.dismiss() }
}
