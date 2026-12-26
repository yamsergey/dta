package io.yamsergey.dta.sidecar.ui.kit

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.yamsergey.dta.sidecar.R
import io.yamsergey.dta.sidecar.ui.Ui

/** The wide screen's parts, the same in every section (FR-072): the list, a divider and what is open. */
object TwoPane {
    const val LIST_DP = 380

    fun of(context: Context, ui: Ui, list: View, detail: View): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(list, LinearLayout.LayoutParams(ui.dp(LIST_DP), ViewGroup.LayoutParams.MATCH_PARENT))
        addView(View(context).apply { setBackgroundColor(ui.color(R.color.dta_sidecar_divider)) }, LinearLayout.LayoutParams(ui.dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
        addView(detail, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
    }

    /** What the empty detail pane says. */
    fun placeholder(context: Context, ui: Ui, text: String): View = ui.label(text, 14f, ui.muted).apply {
        gravity = Gravity.CENTER
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    /** A list row beside its detail: a selected one is on the accent container with a 4 dp accent bar at its edge. */
    fun row(context: Context, ui: Ui, content: View, selected: Boolean, onClick: () -> Unit): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        // The row's own click and ripple give way to the wrapper's: the whole width answers, the bar included.
        content.setOnClickListener(null)
        content.isClickable = false
        content.background = null
        content.setPadding(ui.dp(12), content.paddingTop, content.paddingRight, content.paddingBottom)
        addView(View(context).apply { setBackgroundColor(if (selected) ui.accent else 0) }, LinearLayout.LayoutParams(ui.dp(4), ui.dp(40)))
        addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        background = ui.pressable(if (selected) ui.container else 0, 0)
        setOnClickListener { onClick() }
    }
}

/**
 * The head of what is open beside a list: two lines of text, as an entry has there. No second top bar: the section's own
 * stays. A back arrow only for a level under another, and at most one action.
 */
class PaneHeader(private val ui: Ui, title: String, onBack: (() -> Unit)? = null, action: TopAppBar.Action? = null) {
    private val title = ui.label(title, 16f, ui.text, bold = true, lines = 2)
    private val subtitle = ui.label("", 12f, ui.muted, lines = 1)

    val view: View = LinearLayout(ui.context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ui.dp(if (onBack == null) 16 else 4), ui.dp(4), ui.dp(4), 0)
        onBack?.let { addView(ui.iconButton(R.drawable.dta_sidecar_ic_arrow_back, "Back", ui.text, it)) }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ui.dp(8), 0, ui.dp(8))
            addView(this@PaneHeader.title)
            addView(subtitle)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        action?.let { addView(ui.iconButton(it.icon, it.description, ui.muted, it.onClick)) }
    }

    fun title(text: String, status: String? = null) {
        title.text = text
        subtitle.text = status.orEmpty()
    }
}
