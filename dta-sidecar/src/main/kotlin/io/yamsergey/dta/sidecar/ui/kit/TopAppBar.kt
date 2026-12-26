package io.yamsergey.dta.sidecar.ui.kit

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.yamsergey.dta.sidecar.R
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * The Material 3 small top app bar on platform views: 64 dp, the title in 22 sp Regular, an optional status line under it
 * (12 sp), a back arrow and action icons, each in a 48 dp target with a ripple. One bar per screen: a screen that is
 * pushed over another has its own and the bar below it is hidden.
 */
class TopAppBar(private val ui: Ui) {
    class Action(val icon: Int, val description: String, val onClick: () -> Unit)

    // Two lines: a long app name with the section's name after it wraps instead of losing its end.
    private val title: TextView = ui.label("", 22f, ui.text, lines = 2)
    private val subtitle: TextView = ui.label("", 12f, ui.muted, lines = 1).apply { visibility = View.GONE }
    private val back: ImageView = ui.iconButton(R.drawable.dta_sidecar_ic_arrow_back, "Back", ui.text) {}.apply { visibility = View.GONE }
    private val actions = LinearLayout(ui.context).apply { orientation = LinearLayout.HORIZONTAL }

    val view: LinearLayout = LinearLayout(ui.context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ui.dp(64)
        setBackgroundColor(ui.background)
        setPadding(ui.dp(16), 0, ui.dp(4), 0)
        addView(back)
        addView(LinearLayout(ui.context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title)
            addView(subtitle)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(actions)
    }

    fun title(text: CharSequence, status: CharSequence? = null) {
        title.text = text
        subtitle.text = status ?: ""
        subtitle.visibility = if (status.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** The back arrow, or none (a top-level screen). */
    fun onBack(listener: (() -> Unit)?) {
        back.visibility = if (listener == null) View.GONE else View.VISIBLE
        back.setOnClickListener { listener?.invoke() }
        view.setPadding(if (listener == null) ui.dp(16) else ui.dp(4), 0, ui.dp(4), 0)
    }

    fun actions(vararg list: Action) {
        actions.removeAllViews()
        list.forEach { a -> actions.addView(ui.iconButton(a.icon, a.description, ui.muted, a.onClick)) }
    }
}
