package io.yamsergey.dta.sidecar.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.yamsergey.dta.sidecar.R
import io.yamsergey.dta.sidecar.ui.kit.TypeScale

/**
 * The sidecar's look in a few helpers: Material 3 on platform views (no AndroidX, no Material library; spec 081), the
 * Catppuccin palette as colour roles, the M3 type scale, ripple state layers on everything that can be tapped, 48 dp
 * touch targets. The bigger components (top app bar, navigation bar, tabs, switch, sheet, FAB, search) are in `ui/kit`.
 */
class Ui(val context: Context) {
    private val density = context.resources.displayMetrics.density

    fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    fun color(id: Int): Int = context.resources.getColor(id, context.theme)

    val text get() = color(R.color.dta_sidecar_text)
    val muted get() = color(R.color.dta_sidecar_text_muted)
    val accent get() = color(R.color.dta_sidecar_accent)
    val onAccent get() = color(R.color.dta_sidecar_on_accent)
    val container get() = color(R.color.dta_sidecar_accent_container)
    val onContainer get() = color(R.color.dta_sidecar_on_accent_container)
    val tertiaryContainer get() = color(R.color.dta_sidecar_tertiary_container)
    val onTertiaryContainer get() = color(R.color.dta_sidecar_on_tertiary_container)
    val error get() = color(R.color.dta_sidecar_error)
    val warn get() = color(R.color.dta_sidecar_warn)
    val background get() = color(R.color.dta_sidecar_background)
    val surface get() = color(R.color.dta_sidecar_surface)
    val surface2 get() = color(R.color.dta_sidecar_surface2)
    val surface3 get() = color(R.color.dta_sidecar_surface3)
    val bar get() = color(R.color.dta_sidecar_bar)
    val outline get() = color(R.color.dta_sidecar_outline)
    val divider get() = color(R.color.dta_sidecar_divider)
    val statusOk get() = color(R.color.dta_sidecar_status_ok)
    val statusClient get() = color(R.color.dta_sidecar_status_client)
    val statusServer get() = color(R.color.dta_sidecar_status_server)
    val statusSocket get() = color(R.color.dta_sidecar_status_socket)
    val key get() = color(R.color.dta_sidecar_key)
    val string get() = color(R.color.dta_sidecar_string)
    val number get() = color(R.color.dta_sidecar_number)
    val literal get() = color(R.color.dta_sidecar_literal)
    val socket get() = color(R.color.dta_sidecar_socket)

    /** The height of a chip (Material 3: 32 dp). */
    val chipHeight get() = dp(32)

    private val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    /**
     * A text on the Material 3 type scale: [sp] is snapped to the scale, [bold] asks for Medium (500, not Bold 700);
     * [mono] is for URLs, bodies and JSON only.
     */
    fun label(s: CharSequence, sp: Float = 14f, color: Int = text, mono: Boolean = false, bold: Boolean = false, lines: Int = 0): TextView = TextView(context).apply {
        val style = TypeScale.of(sp, bold)
        this.text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (mono) minOf(style.sp, 13f) else style.sp)
        setTextColor(color)
        typeface = if (mono) Typeface.MONOSPACE else if (style.medium) medium else Typeface.DEFAULT
        if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
    }

    fun rounded(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }

    /** The state layer of Material 3: 12 % of the on-surface colour over whatever is under it (ripple, pressed). */
    private fun stateLayer(): ColorStateList = ColorStateList.valueOf((text and 0x00FFFFFF) or 0x1F000000)

    /** A rounded fill (or none) with the ripple on top, clipped to the same shape. */
    fun pressable(fill: Int, radiusDp: Int, stroke: Int? = null): Drawable {
        val content = if (fill == 0 && stroke == null) null else rounded(fill, radiusDp, stroke)
        val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(radiusDp).toFloat() }
        return RippleDrawable(stateLayer(), content, mask)
    }

    /** Gives any view the ripple on its own background (rows, tabs). */
    fun ripple(view: View, content: Drawable? = view.background): View = view.apply {
        isClickable = true
        background = RippleDrawable(stateLayer(), content, null)
    }

    /** A vector icon of [res], tinted [tint], [sizeDp] square. */
    fun icon(res: Int, tint: Int = muted, sizeDp: Int = 24): Drawable =
        context.getDrawable(res)!!.mutate().apply { setTint(tint); setBounds(0, 0, dp(sizeDp), dp(sizeDp)) }

    /** An icon button: a 24 dp icon in a 48 dp touch target with a round ripple. */
    fun iconButton(res: Int, description: String, tint: Int = muted, onClick: () -> Unit): ImageView = ImageView(context).apply {
        setImageDrawable(icon(res, tint))
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = description
        isClickable = true
        background = pressable(0, 24)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
    }

    /**
     * A filter chip, the multiple-choice kind: 32 dp, 8 dp corners, an outline; selected = a filled container and a check
     * mark. Exclusive choices are not chips: see [segmented] and [choice].
     */
    fun chip(label: String, on: Boolean, onClick: () -> Unit): TextView = chipLike(label, on, 8, onClick)

    /** The exclusive kind of chip, for five or more options: the same size, a full pill shape, still a check mark when selected. */
    fun choice(label: String, on: Boolean, onClick: () -> Unit): TextView = chipLike(label, on, 16, onClick)

    private fun chipLike(label: String, on: Boolean, radiusDp: Int, onClick: () -> Unit): TextView =
        label(label, 14f, if (on) onContainer else muted, bold = true).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(if (on) 8 else 12), 0, dp(12), 0)
            minHeight = chipHeight
            background = if (on) pressable(container, radiusDp) else pressable(0, radiusDp, outline)
            if (on) {
                setCompoundDrawablesRelative(icon(R.drawable.dta_sidecar_ic_check, onContainer, 18), null, null, null)
                compoundDrawablePadding = dp(8)
            }
            isClickable = true
            contentDescription = label
            isSelected = on
            setOnClickListener { onClick() }
        }

    /** A segmented button: 2 to 4 exclusive choices in one 40 dp outlined group; the selected segment is filled and carries a check mark. */
    fun segmented(labels: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        background = rounded(0, 20, outline)
        clipToOutline = true
        val segments = ArrayList<TextView>()
        val checkIcon = icon(R.drawable.dta_sidecar_ic_check, onContainer, 18)
        labels.forEachIndexed { i, name ->
            val on = i == selected
            if (i > 0) addView(View(context).apply { setBackgroundColor(outline) }, LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
            addView(label(name, 14f, if (on) onContainer else text, bold = true, lines = 1).apply {
                segments += this
                gravity = Gravity.CENTER
                setPadding(dp(8), 0, dp(8), 0)
                if (on) {
                    setCompoundDrawablesRelative(checkIcon, null, null, null)
                    compoundDrawablePadding = dp(6)
                }
                background = RippleDrawable(stateLayer(), if (on) GradientDrawable().apply { setColor(container) } else null, null)
                isClickable = true
                contentDescription = name
                isSelected = on
                setOnClickListener { onPick(i) }
            }, LinearLayout.LayoutParams(0, dp(40), 1f))
        }
        // Never cut, and one look: every label has the smallest size any of them needs, and the selected one keeps its check only if it still fits.
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val scaled = context.resources.displayMetrics.scaledDensity
            val rooms = segments.map { (it.width - it.paddingLeft - it.paddingRight).toFloat() }
            if (rooms.any { it <= 0f }) return@addOnLayoutChangeListener
            val paints = segments.map { android.graphics.Paint(it.paint) }
            val widths = segments.mapIndexed { i, tv -> { sp: Float -> paints[i].textSize = sp * scaled; paints[i].measureText(tv.text.toString()) } }
            val c = io.yamsergey.dta.sidecar.ui.kit.FitText.common(rooms, segments.indices.map { if (it == selected) dp(24).toFloat() else 0f }, widths, 14f, 10f)
            segments.forEachIndexed { i, tv ->
                if (kotlin.math.abs(tv.textSize / scaled - c.sp) > 0.1f) tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, c.sp)
                if (i == selected) tv.setCompoundDrawablesRelative(if (c.checks[i]) checkIcon else null, null, null, null)
            }
        }
    }

    /** A button: 40 dp, fully rounded; [fill] is the main action, [tonal] the quiet one, else outlined. */
    fun button(label: String, fill: Boolean = false, tonal: Boolean = false, icon: Int? = null, onClick: () -> Unit): TextView {
        val ink = if (fill) onAccent else if (tonal) onContainer else accent
        return label(label, 14f, ink, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(if (icon != null) 16 else 24), 0, dp(24), 0)
            if (icon != null) {
                setCompoundDrawablesRelative(icon(icon, ink, 18), null, null, null)
                compoundDrawablePadding = dp(8)
            }
            minHeight = dp(40)
            background = when {
                fill -> pressable(accent, 20)
                tonal -> pressable(container, 20)
                else -> pressable(0, 20, outline)
            }
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    /** A text button: 40 dp, no container, the label in the accent, a ripple. */
    fun textButton(label: String, onClick: () -> Unit): TextView = label(label, 14f, accent, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(12), 0, dp(12), 0)
        minHeight = dp(40)
        background = pressable(0, 20)
        isClickable = true
        setOnClickListener { onClick() }
    }

    fun divider(): View = View(context).apply {
        setBackgroundColor(color(R.color.dta_sidecar_divider))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    /** A rounded note strip ("<App> isn't running …"). */
    fun note(s: CharSequence): TextView = label(s, 14f, muted).apply {
        background = rounded(surface2, 12)
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }

    fun matchWidth(heightPx: Int = ViewGroup.LayoutParams.WRAP_CONTENT) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx)
}
