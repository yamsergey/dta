package io.yamsergey.dta.sidecar.ui.kit

import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import io.yamsergey.dta.sidecar.R
import io.yamsergey.dta.sidecar.ui.Ui

/** The Material 3 extended FAB: 56 dp, 16 dp corners, the accent container, an icon and a 14 sp Medium label, a shadow. */
fun Ui.fab(label: String, icon: Int, onClick: () -> Unit): LinearLayout = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER
    minimumHeight = dp(56)
    setPadding(dp(16), 0, dp(20), 0)
    background = pressable(container, 16)
    elevation = dp(3).toFloat()
    isClickable = true
    contentDescription = label
    addView(ImageView(context).apply { setImageDrawable(icon(icon, onContainer)) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(12) })
    addView(label(label, 14f, onContainer, bold = true))
    setOnClickListener { onClick() }
}

/**
 * The Material 3 search bar around an [edit] the screen already owns: 56 dp, fully rounded, a search icon, a 16 sp hint, a
 * clear button when there is text, and a 2 dp accent outline while it has focus.
 */
fun Ui.searchBar(edit: EditText): FrameLayout = FrameLayout(context).apply {
    val clear = iconButton(R.drawable.dta_sidecar_ic_close, "Clear", muted) { edit.setText("") }.apply { visibility = clearShown(edit.text) }
    fun paint(focused: Boolean) { background = rounded(surface2, 28, null).apply { if (focused) setStroke(dp(2), accent) } }
    paint(false)
    edit.background = null
    edit.setPadding(0, 0, 0, 0)
    edit.textSize = 16f
    edit.setOnFocusChangeListener { _, f -> paint(f) }
    edit.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { clear.visibility = clearShown(s) }
        override fun afterTextChanged(s: Editable?) {}
    })
    addView(ImageView(context).apply { setImageDrawable(icon(R.drawable.dta_sidecar_ic_search, muted)) }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER_VERTICAL or Gravity.START).apply { leftMargin = dp(16) })
    addView(edit, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { leftMargin = dp(56); rightMargin = dp(56) })
    addView(clear, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.END).apply { rightMargin = dp(4) })
}

private fun clearShown(text: CharSequence?): Int = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
