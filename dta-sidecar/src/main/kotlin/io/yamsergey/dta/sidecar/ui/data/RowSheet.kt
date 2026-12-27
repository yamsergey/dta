package io.yamsergey.dta.sidecar.ui.data

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui
import io.yamsergey.dta.sidecar.ui.json.GraphText
import io.yamsergey.dta.sidecar.ui.json.JsonView
import io.yamsergey.dta.sidecar.ui.json.JsonViewModel
import java.util.concurrent.ExecutorService

/**
 * One row in a sheet: every cell with its value (milliseconds also as a date), JSON and long text opened formatted
 * ([JsonView]), Edit on a cell and Delete after a confirmation. Changes run on [worker]; a refusal is shown in the sheet.
 */
class RowSheet(
    private val context: Context,
    private val session: SidecarSession,
    private val ui: Ui,
    private val model: TableModel,
    private val row: TableModel.Row,
    private val worker: ExecutorService,
) {
    /** What a screen built again opens: the row, the column being edited with what was typed, and the question on top. */
    class Kept(val row: TableModel.Row, val column: String?, val typed: EditValueSheet.Typed?, val asking: Boolean)

    private var sheet: Dialog? = null
    private var editing: Pair<String, EditValueSheet>? = null
    private var question: Dialog? = null

    fun keep(): Kept? {
        if (sheet?.isShowing != true) return null
        val edit = editing?.let { (column, e) -> e.open()?.let { column to it } }
        return Kept(row, edit?.first, edit?.second, question?.isShowing == true)
    }

    fun close() {
        editing?.second?.close()
        question?.dismiss()
        sheet?.dismiss()
    }

    fun show(kept: Kept? = null) {
        val dialog = io.yamsergey.dta.sidecar.ui.kit.SheetDialog(context)
        sheet = dialog
        val edits = mutableMapOf<String, (EditValueSheet.Typed?) -> Unit>()
        val problem = ui.label("", 12f, ui.error)
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val reason = model.state.readOnlyReason
        row.cells.forEach { c ->
            column.addView(ui.label(c.column, 12f, ui.muted).apply { setPadding(0, ui.dp(8), 0, ui.dp(2)) })
            if (c.json || c.long) {
                column.addView(JsonView(context, JsonViewModel(c.text, session.settings, GraphText.measure())))
            } else {
                column.addView(ui.label(c.text + (c.date?.let { "   $it" } ?: ""), 13f, if (c.isNull) ui.muted else ui.text, mono = true).apply { setTextIsSelectable(true) })
            }
            if (reason == null && c.cell.type != io.yamsergey.dta.protocol.data.CellType.BLOB) {
                val edit = { typed: EditValueSheet.Typed? ->
                    val asked = EditValueSheet(context, ui, c.column, c.cell.type.name.lowercase(), if (c.isNull) "" else c.text, restore = typed) { text, done ->
                        worker.execute {
                            val error = try { model.edit(row, c.column, text); null } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                            session.runOnMain { done(error); if (error == null) dialog.dismiss() }
                        }
                    }
                    editing = c.column to asked
                    asked.show()
                }
                edits[c.column] = edit
                column.addView(ui.button("Edit", tonal = true) { edit(null) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(32)).apply { topMargin = ui.dp(4) })
            }
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(16))
            background = ui.rounded(ui.surface, 24)
            addView(ScrollView(context).apply { addView(column) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            reason?.let { addView(ui.note(it)) }
            addView(problem)
            if (reason == null) addView(ui.button("Delete row", tonal = false) { confirm(dialog, problem) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(40)).apply { topMargin = ui.dp(10) })
        }
        dialog.setContentView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (context.resources.displayMetrics.heightPixels * 0.8f).toInt()))
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        dialog.show()
        if (kept?.asking == true) confirm(dialog, problem)
        kept?.column?.let { edits[it]?.invoke(kept.typed) }
        // A sheet that was over this one (a node's "Copy value") goes over it again, not under.
        if (kept != null) io.yamsergey.dta.sidecar.ui.kit.OpenDialogs.openAgain(context)
    }

    private fun confirm(dialog: Dialog, problem: android.widget.TextView) {
        AlertDialog.Builder(context).setTitle("Delete this row?").setMessage("The app is told at once; this cannot be undone here.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                worker.execute {
                    val error = try { model.delete(row); null } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                    session.runOnMain { if (error == null) dialog.dismiss() else problem.text = error }
                }
            }.show().also { question = it; io.yamsergey.dta.sidecar.ui.kit.OpenDialogs.add(it) }
    }
}
