package io.yamsergey.dta.sidecar.ui.kit

import android.content.Context
import android.view.View
import android.view.ViewGroup

/** Children in lines, a child that does not fit starting the next one (chips that wrap, as in the approved mockup). */
class FlowLayout(context: Context, private val hGap: Int, private val vGap: Int) : ViewGroup(context) {
    class Arranged(val positions: List<Pair<Int, Int>>, val widths: List<Int>, val size: Pair<Int, Int>)

    private var arranged = Arranged(emptyList(), emptyList(), 0 to 0)

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val max = MeasureSpec.getSize(widthSpec).takeIf { MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED } ?: Int.MAX_VALUE
        val kids = (0 until childCount).map(::getChildAt).filter { it.visibility != View.GONE }
        kids.forEach { it.measure(MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)) }
        arranged = arrange(kids.map { it.measuredWidth to it.measuredHeight }, max, hGap, vGap)
        kids.forEachIndexed { i, k ->
            if (k.measuredWidth != arranged.widths[i]) k.measure(MeasureSpec.makeMeasureSpec(arranged.widths[i], MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(k.measuredHeight, MeasureSpec.EXACTLY))
        }
        setMeasuredDimension(resolveSize(arranged.size.first, widthSpec), resolveSize(arranged.size.second, heightSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val kids = (0 until childCount).map(::getChildAt).filter { it.visibility != View.GONE }
        kids.forEachIndexed { i, k ->
            val (x, y) = arranged.positions.getOrNull(i) ?: return@forEachIndexed
            k.layout(x, y, x + k.measuredWidth, y + k.measuredHeight)
        }
    }

    companion object {
        /** Positions of boxes of [sizes] (width to height) in lines no wider than [maxWidth]; a box wider than the line is cut to it. */
        fun arrange(sizes: List<Pair<Int, Int>>, maxWidth: Int, hGap: Int, vGap: Int): Arranged {
            val positions = ArrayList<Pair<Int, Int>>()
            val widths = ArrayList<Int>()
            var x = 0
            var y = 0
            var lineHeight = 0
            var widest = 0
            for ((w0, h) in sizes) {
                val w = minOf(w0, maxWidth)
                if (x > 0 && x + w > maxWidth) { y += lineHeight + vGap; x = 0; lineHeight = 0 }
                positions += x to y
                widths += w
                x += w
                widest = maxOf(widest, x)
                lineHeight = maxOf(lineHeight, h)
                x += hGap
            }
            return Arranged(positions, widths, widest to if (sizes.isEmpty()) 0 else y + lineHeight)
        }
    }
}
