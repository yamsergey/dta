package io.yamsergey.dta.sidecar.ui.layout

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * The captured screenshot, fitted into its box, with the chosen node's bounds drawn on it; a tap reports the point in picture
 * pixels ([onPoint]) so the model can choose the node under it. Platform view, no gestures beyond the tap.
 */
class ScreenshotView(context: Context, private val accent: Int, private val dim: Int) : View(context) {
    var bitmap: Bitmap? = null
        set(value) { field = value; requestLayout(); invalidate() }
    var highlight: LayoutModel.Box? = null
        set(value) { field = value; invalidate() }
    var onPoint: (Float, Float) -> Unit = { _, _ -> }

    private val fill = Paint().apply { color = (accent and 0x00FFFFFF) or 0x33000000; style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; style = Paint.Style.STROKE; strokeWidth = resources.displayMetrics.density * 2f }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dim; style = Paint.Style.STROKE; strokeWidth = 1f }
    private val shade = Paint().apply { color = 0x66000000 }
    private val dest = RectF()

    private fun fit(): RectF? {
        val b = bitmap ?: return null
        val scale = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * scale
        val h = b.height * scale
        dest.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        return dest
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        val d = fit() ?: return
        canvas.drawBitmap(b, null, d, null)
        highlight?.let { h ->
            val s = d.width() / b.width
            val r = RectF(d.left + h.left * s, d.top + h.top * s, d.left + h.right * s, d.top + h.bottom * s)
            canvas.save()
            canvas.clipRect(d)
            canvas.drawRect(r, fill)
            canvas.drawRect(r, stroke)
            canvas.restore()
        }
        canvas.drawRect(d, frame)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null) return false
        if (event.action == MotionEvent.ACTION_DOWN) return true
        if (event.action == MotionEvent.ACTION_UP) {
            val b = bitmap ?: return true
            val d = fit() ?: return true
            if (d.contains(event.x, event.y)) {
                val s = b.width / d.width()
                performClick()
                onPoint((event.x - d.left) * s, (event.y - d.top) * s)
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
