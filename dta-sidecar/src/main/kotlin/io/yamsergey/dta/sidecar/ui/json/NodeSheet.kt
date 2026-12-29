package io.yamsergey.dta.sidecar.ui.json

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.Toast
import io.yamsergey.dta.present.network.DataNode
import io.yamsergey.dta.sidecar.ui.Ui

/** A bottom sheet for one node: its path and value, Copy value and Copy path. */
class NodeSheet(private val context: Context, private val ui: Ui, private val model: JsonViewModel, private val node: DataNode) {
    fun show() {
        val dialog = io.yamsergey.dta.sidecar.ui.kit.SheetDialog(context)
        val (kept, at) = model to node
        dialog.again = { c -> NodeSheet(c, Ui(c), kept, at).show() }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(16))
            background = ui.rounded(ui.surface, 24)
            addView(ui.label(node.key, 18f, ui.text, bold = true))
            addView(ui.label(model.copyPath(node), 12.5f, ui.muted, mono = true).apply { setPadding(0, ui.dp(2), 0, ui.dp(8)) })
            addView(ui.label(node.summary, 13f, ui.text, mono = true, lines = 4).apply { setPadding(0, 0, 0, ui.dp(12)) })
            model.cutNotes(node).takeIf { it.isNotEmpty() }?.let { notes ->
                addView(ui.label("Copy value holds only what is read. ${notes.joinToString("; ")}.", 12f, ui.muted).apply { setPadding(0, 0, 0, ui.dp(12)) })
            }
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(ui.button("Copy value", fill = true) { copy("value", model.copyValue(node)); dialog.dismiss() }, LinearLayout.LayoutParams(0, ui.dp(40), 1f).apply { rightMargin = ui.dp(8) })
                addView(ui.button("Copy path") { copy("path", model.copyPath(node)); dialog.dismiss() }, LinearLayout.LayoutParams(0, ui.dp(40), 1f))
            })
        }
        dialog.setContentView(column)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        dialog.show()
    }

    private fun copy(what: String, text: String) {
        io.yamsergey.dta.sidecar.ui.network.OutgoingText.copyRefusal(text)?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show(); return }
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("DTA", text))
        Toast.makeText(context, "Copied $what", Toast.LENGTH_SHORT).show()
    }
}
