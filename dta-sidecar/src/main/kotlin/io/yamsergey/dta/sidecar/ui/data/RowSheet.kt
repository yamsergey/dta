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
    fun show() {
        val dialog = io.yamsergey.dta.sidecar.ui.kit.SheetDialog(context)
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
                column.addView(ui.button("Edit", tonal = true) {
                    EditValueSheet(context, ui, c.column, c.cell.type.name.lowercase(), if (c.isNull) "" else c.text) { text, done ->
                        worker.execute {
                            val error = try { model.edit(row, c.column, text); null } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                            session.runOnMain { done(error); if (error == null) dialog.dismiss() }
                        }
                    }.show()
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(32)).apply { topMargin = ui.dp(4) })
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
    }

    private fun confirm(dialog: Dialog, problem: android.widget.TextView) {
        AlertDialog.Builder(context).setTitle("Delete this row?").setMessage("The app is told at once; this cannot be undone here.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                worker.execute {
                    val error = try { model.delete(row); null } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                    session.runOnMain { if (error == null) dialog.dismiss() else problem.text = error }
                }
            }.show().also(io.yamsergey.dta.sidecar.ui.kit.OpenDialogs::add)
    }
}
