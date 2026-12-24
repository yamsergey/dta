package io.yamsergey.dta.sidecar.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import io.yamsergey.dta.sidecar.R

/** The sidecar's look in a few helpers: Material 3 colours and shapes on platform views (no AndroidX, no Material library). */
class Ui(val context: Context) {
    private val density = context.resources.displayMetrics.density

    fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    fun color(id: Int): Int = context.resources.getColor(id, context.theme)

    val text get() = color(R.color.dta_sidecar_text)
    val muted get() = color(R.color.dta_sidecar_text_muted)
    val accent get() = color(R.color.dta_sidecar_accent)
    val onAccent get() = color(R.color.dta_sidecar_on_accent)
    val container get() = color(R.color.dta_sidecar_accent_container)
    val error get() = color(R.color.dta_sidecar_error)
    val warn get() = color(R.color.dta_sidecar_warn)
    val surface get() = color(R.color.dta_sidecar_surface)
    val surface2 get() = color(R.color.dta_sidecar_surface2)
    val outline get() = color(R.color.dta_sidecar_outline)
    val key get() = color(R.color.dta_sidecar_key)
    val string get() = color(R.color.dta_sidecar_string)
    val number get() = color(R.color.dta_sidecar_number)
    val socket get() = color(R.color.dta_sidecar_socket)

    fun label(s: CharSequence, sp: Float = 14f, color: Int = text, mono: Boolean = false, bold: Boolean = false, lines: Int = 0): TextView = TextView(context).apply {
        this.text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        typeface = if (mono) Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL) else if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
    }

    fun rounded(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }

    /** A filter chip: outlined, or filled with the accent container when [on]. */
    fun chip(label: String, on: Boolean, onClick: () -> Unit): TextView = label(label, 13f, if (on) text else muted).apply {
        gravity = Gravity.CENTER
        setPadding(dp(10), 0, dp(10), 0)
        minHeight = dp(28)
        background = if (on) rounded(container, 8) else rounded(0, 8, outline)
        isClickable = true
        contentDescription = label
        setOnClickListener { onClick() }
    }

    /** A button: [fill] is the main action, [tonal] the quiet one, else outlined. */
    fun button(label: String, fill: Boolean = false, tonal: Boolean = false, onClick: () -> Unit): TextView =
        label(label, 14f, if (fill) onAccent else if (tonal) text else accent, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            minHeight = dp(40)
            background = when {
                fill -> rounded(accent, 20)
                tonal -> rounded(container, 20)
                else -> rounded(0, 20, outline)
            }
            isClickable = true
            setOnClickListener { onClick() }
        }

    fun divider(): View = View(context).apply {
        setBackgroundColor(color(R.color.dta_sidecar_divider))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    /** A rounded note strip ("<App> isn't running …"). */
    fun note(s: CharSequence): TextView = label(s, 13f, muted).apply {
        background = rounded(surface2, 12)
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    fun matchWidth(heightPx: Int = ViewGroup.LayoutParams.WRAP_CONTENT) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx)
}
