package io.yamsergey.dta.sidecar.ui.kit

import io.yamsergey.dta.sidecar.ui.layOutNow
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * Material 3 primary tabs: 48 dp, the label in 14 sp Medium, the selected one in the accent colour with a 3 dp rounded
 * indicator under it; a 1 dp divider under the row.
 */
class Tabs(private val ui: Ui, private val onPick: (Int) -> Unit) {
    private val labels = ArrayList<TextView>()
    private val indicators = ArrayList<View>()
    private val row = LinearLayout(ui.context).apply { orientation = LinearLayout.HORIZONTAL }

    val view: LinearLayout = LinearLayout(ui.context).apply {
        orientation = LinearLayout.VERTICAL
        addView(row, ui.matchWidth(ui.dp(48)))
        addView(ui.divider())
    }

    private val redraw = io.yamsergey.dta.sidecar.ui.Redraw { view.layOutNow() }

    fun set(names: List<String>, selected: Int) {
        redraw.of(names) { build(names) }
        select(selected)
    }

    private fun build(names: List<String>) {
        row.removeAllViews()
        labels.clear()
        indicators.clear()
        names.forEachIndexed { i, name ->
            val label = ui.label(name, 14f, ui.muted, bold = true, lines = 1).apply { gravity = Gravity.CENTER }
            val indicator = View(ui.context)
            labels += label
            indicators += indicator
            val cell = FrameLayout(ui.context).apply {
                contentDescription = name
                background = ui.pressable(0, 0)
                isClickable = true
                setOnClickListener { onPick(i) }
                addView(label, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    weightSum = 100f
                    addView(View(context), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 22f))
                    addView(indicator, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 56f))
                    addView(View(context), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 22f))
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(3), Gravity.BOTTOM))
            }
            row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
    }

    fun select(index: Int) {
        labels.forEachIndexed { i, l ->
            val on = i == index
            l.setTextColor(if (on) ui.accent else ui.muted)
            l.isSelected = on
            indicators[i].background = if (on) android.graphics.drawable.GradientDrawable().apply {
                setColor(ui.accent)
                val r = ui.dp(3).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            } else null
        }
    }
}
