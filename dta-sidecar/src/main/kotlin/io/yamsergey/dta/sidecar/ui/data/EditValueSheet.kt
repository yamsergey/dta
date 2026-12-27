package io.yamsergey.dta.sidecar.ui.data

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * A bottom sheet to change one value: the key and type, the text, Cancel and Save. [save] runs the change off the main
 * thread and calls back with null (done: the sheet closes) or the reason it was refused (shown in the sheet).
 */
class EditValueSheet(
    private val context: Context,
    private val ui: Ui,
    private val key: String,
    private val type: String,
    private val current: String,
    private val how: String = "saved through the app: it sees the new value at once",
    /** What was typed before the screen was built again; [current] otherwise. */
    private val restore: Typed? = null,
    private val save: (String, (String?) -> Unit) -> Unit,
) {
    /** The field of an open sheet: its text, whether it was being typed in, and whether the keyboard was on the screen. */
    class Typed(val text: String, val focused: Boolean, val keyboard: Boolean)

    private var dialog: io.yamsergey.dta.sidecar.ui.kit.SheetDialog? = null
    private var input: EditText? = null

    /** What is typed, while the sheet is open; null once it is closed. */
    fun open(): Typed? = input?.takeIf { dialog?.isShowing == true }?.let { Typed(it.text.toString(), it.hasFocus(), dialog?.keyboardShown == true) }

    fun close() { dialog?.dismiss() }

    fun show() {
        val dialog = io.yamsergey.dta.sidecar.ui.kit.SheetDialog(context)
        this.dialog = dialog
        val input = EditText(context).apply {
            setText(restore?.text ?: current)
            setTextColor(ui.text)
            textSize = 14f
            maxLines = 6
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = ui.rounded(ui.surface2, 8)
            setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
            setSelection(text.length)
        }
        this.input = input
        val problem = ui.label("", 12f, ui.error)
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(16))
            background = ui.rounded(ui.surface, 24)
            addView(ui.label(key, 18f, ui.text, bold = true))
            addView(ui.label("$type · $how", 12f, ui.muted, mono = true).apply { setPadding(0, ui.dp(2), 0, ui.dp(8)) })
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(problem.apply { setPadding(0, ui.dp(6), 0, 0) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, ui.dp(12), 0, 0)
                addView(ui.button("Cancel") { dialog.dismiss() }, LinearLayout.LayoutParams(0, ui.dp(40), 1f).apply { rightMargin = ui.dp(8) })
                addView(ui.button("Save", fill = true) {
                    problem.text = "Saving…"
                    save(input.text.toString()) { error -> if (error == null) dialog.dismiss() else problem.text = error }
                }, LinearLayout.LayoutParams(0, ui.dp(40), 1f))
            })
        }
        dialog.setContentView(column)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
        dialog.show()
        // Just opened, it is for typing; built again, its field is as it was.
        if (restore == null) dialog.keyboardFor(input, true) else if (restore.focused) dialog.keyboardFor(input, restore.keyboard)
    }
}
