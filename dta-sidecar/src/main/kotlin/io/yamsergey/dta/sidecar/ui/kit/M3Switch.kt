package io.yamsergey.dta.sidecar.ui.kit

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Checkable
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * The Material 3 switch, 52x32 dp: a rounded track (the accent when on, the surface with an outline when off), a thumb of
 * 24 dp when on and 16 dp when off with a check mark when on. Reads as a Switch to accessibility.
 */
class M3Switch(context: Context, private val ui: Ui) : View(context), Checkable {
    private var on = false
    private var position = 0f // 0 off, 1 on
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var listener: ((Boolean) -> Unit)? = null
    private var moving: ValueAnimator? = null

    init {
        isClickable = true
        minimumWidth = ui.dp(52)
        minimumHeight = ui.dp(48)
        foreground = RippleDrawable(ColorStateList.valueOf((ui.text and 0x00FFFFFF) or 0x1F000000), null, GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFFFFFFF.toInt()) })
        setOnClickListener { setChecked(!on); listener?.invoke(on) }
    }

    fun onChange(l: (Boolean) -> Unit) { listener = l }

    override fun isChecked() = on
    override fun toggle() = setChecked(!on)
    override fun setChecked(checked: Boolean) {
        if (checked == on) return
        on = checked
        moving?.cancel()
        moving = ValueAnimator.ofFloat(position, if (on) 1f else 0f).apply {
            duration = 150
            addUpdateListener { position = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    /** Sets the state without animating (a list that is drawn again). */
    fun set(checked: Boolean) {
        moving?.cancel()
        on = checked
        position = if (on) 1f else 0f
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(ui.dp(52), ui.dp(48))

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val track = RectF(cx - ui.dp(26), cy - ui.dp(16), cx + ui.dp(26), cy + ui.dp(16))
        val radius = ui.dp(16).toFloat()
        paint.style = Paint.Style.FILL
        paint.color = blend(ui.surface3, ui.accent, position)
        canvas.drawRoundRect(track, radius, radius, paint)
        if (position < 1f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = ui.dp(2).toFloat()
            paint.color = withAlpha(ui.outline, ((1f - position) * 255).toInt())
            val inset = ui.dp(1).toFloat()
            canvas.drawRoundRect(RectF(track.left + inset, track.top + inset, track.right - inset, track.bottom - inset), radius - inset, radius - inset, paint)
        }
        val thumbR = ui.dp(8) + (ui.dp(4) * position)
        val travel = ui.dp(26) - ui.dp(16)
        val tx = cx - travel + (2 * travel * position)
        paint.style = Paint.Style.FILL
        paint.color = blend(ui.outline, ui.onAccent, position)
        canvas.drawCircle(tx, cy, thumbR, paint)
        if (position > 0.5f) {
            paint.color = ui.accent
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = ui.dp(2).toFloat()
            paint.strokeCap = Paint.Cap.ROUND
            val s = ui.dp(4).toFloat()
            canvas.drawLine(tx - s, cy, tx - s / 3, cy + s * 0.8f, paint)
            canvas.drawLine(tx - s / 3, cy + s * 0.8f, tx + s, cy - s * 0.7f, paint)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = on
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(x: Int, y: Int) = (x + (y - x) * t).toInt()
        return android.graphics.Color.argb(ch(a ushr 24, b ushr 24), ch((a shr 16) and 0xFF, (b shr 16) and 0xFF), ch((a shr 8) and 0xFF, (b shr 8) and 0xFF), ch(a and 0xFF, b and 0xFF))
    }

    private fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
}
