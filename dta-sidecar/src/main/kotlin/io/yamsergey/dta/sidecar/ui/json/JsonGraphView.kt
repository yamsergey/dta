package io.yamsergey.dta.sidecar.ui.json

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import io.yamsergey.dta.present.data.ValueSummary
import io.yamsergey.dta.present.network.DataGraph
import io.yamsergey.dta.present.network.GraphCard
import io.yamsergey.dta.present.network.GraphStyle
import io.yamsergey.dta.present.network.NodeKind
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * The graph (feature 081, FR-020): a card per object or array, left to right, an arrow from a row to its nested card.
 * A tap on a row opens or closes the card below it, "+N more" shows all rows, the last row of a cut list reads on; one finger pans, two zoom. Drawn in
 * density-independent units under one matrix; the layout comes from the shared [GraphLayout][io.yamsergey.dta.present.network.GraphLayout]
 * with this view's own text measure.
 */
class JsonGraphView(
    context: Context,
    private val ui: Ui,
    model: JsonViewModel,
    /** Reads on in a cut list ([JsonViewModel.More.id]). */
    private val onReadMore: (Any) -> Unit,
    private val say: (String) -> Unit,
) : View(context) {
    private var model = model
    private val density = context.resources.displayMetrics.density
    private val style = GraphStyle()
    private val text = GraphText.paint()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f; color = ui.muted }

    private var zoom = 1f
    private var tx = 0f
    private var ty = 0f
    private var laidOut: DataGraph? = null
    private var needsFit = true

    private val pan = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            parent?.requestDisallowInterceptTouchEvent(true)
            tx -= dx; ty -= dy
            invalidate()
            return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean { tap(e.x, e.y); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean { fit(); return true }
    })

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val next = (zoom * d.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
            val k = next / zoom
            tx = d.focusX - (d.focusX - tx) * k
            ty = d.focusY - (d.focusY - ty) * k
            zoom = next
            invalidate()
            return true
        }
    })

    /** More of the same value was read: the cards are laid out again, the view stays where it is. */
    fun update(next: JsonViewModel) {
        model = next
        laidOut = null
        invalidate()
    }

    /** The whole graph in view, as large as fits and never larger than 1:1. */
    fun fit() {
        val f = model.fit((width / density).toInt(), (height / density).toInt(), MARGIN)
        zoom = f.scale
        tx = f.dx * density
        ty = f.dy * density
        invalidate()
    }

    fun expandAll() {
        val truncated = model.expandAllCards()
        say(if (truncated) "Showing the first ${io.yamsergey.dta.present.network.GraphLayout.MAX_CARDS} cards. Open the rest from their rows." else "")
        refit()
    }

    fun collapseAll() {
        model.collapseAllCards()
        say("")
        refit()
    }

    /** The graph changed as a whole: lay it out again and fit it now; before the view has a size, when it gets one. */
    private fun refit() {
        laidOut = null
        if (width > 0) fit() else needsFit = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (needsFit && w > 0) { fit(); needsFit = false }
    }

    private var panning = false
    private var lastX = 0f
    private var lastY = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val phase = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = event.x; lastY = event.y; panning = false; GraphTouch.Phase.DOWN }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> GraphTouch.Phase.UP
            else -> GraphTouch.Phase.MOVE
        }
        val g = graph()
        val unit = density * zoom
        val dx = event.x - lastX
        val dy = event.y - lastY
        lastX = event.x; lastY = event.y
        // The page must not take the gesture: asked on touch down, kept while panning, pinching or with room to pan.
        val claim = GraphTouch.disallowParent(
            phase, scale.isInProgress || event.pointerCount > 1, panning,
            GraphTouch.room(g.width * unit, width.toFloat()), GraphTouch.room(g.height * unit, height.toFloat()), dx, dy)
        parent?.requestDisallowInterceptTouchEvent(claim)
        scale.onTouchEvent(event)
        if (!scale.isInProgress) pan.onTouchEvent(event)
        if (phase == GraphTouch.Phase.MOVE && claim && (Math.abs(dx) > 0f || Math.abs(dy) > 0f)) panning = true
        return true
    }

    private fun graph(): DataGraph = laidOut ?: model.graph().also { laidOut = it }

    private fun tap(x: Float, y: Float) {
        val unit = density * zoom
        val gx = (x - tx) / unit
        val gy = (y - ty) / unit
        val g = graph()
        val card = g.cards.firstOrNull { gx >= it.x && gx <= it.x + it.width && gy >= it.y && gy <= it.y + it.height }
        if (card == null) { model.selectCard(null); invalidate(); return }
        model.selectCard(card.path)
        invalidate()
        val index = ((gy - card.y - style.titleHeight) / style.rowHeight).toInt()
        val row = card.rows.getOrNull(index) ?: return
        when {
            row.cut -> { model.readsOn(row)?.let(onReadMore); return }
            row.more > 0 -> model.showAllRows(card.path)
            row.container -> model.toggleCard(row.path)
            else -> return
        }
        laidOut = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val g = graph()
        canvas.save()
        canvas.translate(tx, ty)
        canvas.scale(density * zoom, density * zoom)
        g.edges.forEach { e ->
            val from = g.card(e.from) ?: return@forEach
            val to = g.card(e.to) ?: return@forEach
            val sx = (from.x + from.width).toFloat()
            val sy = from.y + style.titleHeight + e.row * style.rowHeight + style.rowHeight / 2f
            val ex = to.x.toFloat()
            val ey = to.y + style.titleHeight / 2f
            val mid = (sx + ex) / 2
            canvas.drawPath(Path().apply { moveTo(sx, sy); cubicTo(mid, sy, mid, ey, ex, ey) }, edge)
        }
        g.cards.forEach { drawCard(canvas, it) }
        canvas.restore()
    }

    private fun drawCard(canvas: Canvas, c: GraphCard) {
        val box = RectF(c.x.toFloat(), c.y.toFloat(), (c.x + c.width).toFloat(), (c.y + c.height).toFloat())
        val picked = c.path == model.selectedCard
        fill.color = ui.surface; canvas.drawRoundRect(box, 10f, 10f, fill)
        line.color = if (picked) ui.accent else ui.outline
        line.strokeWidth = if (picked) 3f else 1f
        canvas.drawRoundRect(box, 10f, 10f, line)
        line.strokeWidth = 1f
        fill.color = if (picked) ui.container else ui.surface2
        canvas.drawRoundRect(RectF(box.left, box.top, box.right, box.top + style.titleHeight), 10f, 10f, fill)
        // Nothing runs over the card's border: a card has a greatest width, and its texts are cut to it.
        canvas.save()
        canvas.clipRect(box)
        val room = c.width - style.padding * 2
        val widthOf: (String) -> Int = { kotlin.math.ceil(text.measureText(it)).toInt() }
        text.color = if (picked) ui.onContainer else ui.muted
        canvas.drawText(ValueSummary.cut(c.title, room, widthOf), box.left + style.padding, box.top + style.titleHeight - 8f, text)
        c.rows.forEachIndexed { i, r ->
            val base = box.top + style.titleHeight + i * style.rowHeight + style.rowHeight - 6f
            if (r.more > 0 || r.cut) {
                text.color = ui.accent
                canvas.drawText(io.yamsergey.dta.present.network.GraphLayout.fitRow(r.text, r.tail, room, widthOf), box.left + style.padding, base, text)
                return@forEachIndexed
            }
            val arrow = if (!r.container) "" else if (r.expanded) CardText.OPEN else CardText.CLOSED
            val shown = CardText.row(if (r.key.isEmpty()) "" else r.key + ": ", r.text, arrow, room, widthOf)
            text.color = ui.key
            val keyText = shown.key
            canvas.drawText(keyText, box.left + style.padding, base, text)
            text.color = when (r.kind) {
                NodeKind.STRING -> ui.string
                NodeKind.NUMBER -> ui.number
                NodeKind.BOOLEAN -> ui.key
                else -> ui.muted
            }
            canvas.drawText(shown.value, box.left + style.padding + text.measureText(keyText), base, text)
        }
        canvas.restore()
    }

    companion object {
        private const val MIN_ZOOM = 0.05f
        private const val MAX_ZOOM = 4f
        private const val MARGIN = 16
    }
}

/** The graph's text: one paint for laying cards out and for drawing them, so a card is as wide as its text. */
object GraphText {
    fun paint(): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f; typeface = Typeface.MONOSPACE }

    /** Width of a text in the graph's own units (dp at zoom 1), for [JsonViewModel]. */
    fun measure(): (String) -> Int {
        val paint = paint()
        // With room for the ▸ a row that opens ends with, which the layout's row text does not have.
        return { kotlin.math.ceil(paint.measureText(it + CardText.CLOSED)).toInt() }
    }
}
