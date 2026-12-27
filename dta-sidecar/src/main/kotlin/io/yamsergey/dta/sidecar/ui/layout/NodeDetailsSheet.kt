package io.yamsergey.dta.sidecar.ui.layout

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import io.yamsergey.dta.sidecar.ui.Ui

/** A bottom sheet for the chosen node: its name and place in the code, then text, bounds, size in dp, clickable, semantics. */
class NodeDetailsSheet(private val context: Context, private val ui: Ui, private val model: LayoutModel) {
    fun show() {
        val dialog = io.yamsergey.dta.sidecar.ui.kit.SheetDialog(context)
        val kept = model
        dialog.again = { c -> NodeDetailsSheet(c, Ui(c), kept).show() }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(16))
            background = ui.rounded(ui.surface, 24)
            addView(ui.label(model.detailsTitle, 18f, ui.text, bold = true))
            addView(ui.label(model.detailsSubtitle, 12.5f, ui.muted, mono = true).apply { setPadding(0, ui.dp(2), 0, ui.dp(8)) })
            model.details.forEach { (k, v) ->
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, ui.dp(4), 0, ui.dp(4))
                    addView(ui.label(k, 13f, ui.muted), LinearLayout.LayoutParams(ui.dp(86), ViewGroup.LayoutParams.WRAP_CONTENT))
                    addView(ui.label(v, 13f, ui.text, mono = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                })
            }
            addView(ui.label("The code location opens in Android Studio when DTA is connected on your computer.", 12f, ui.muted).apply { setPadding(0, ui.dp(10), 0, 0) })
        }
        dialog.setContentView(ScrollView(context).apply { addView(column) })
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        dialog.show()
    }
}
