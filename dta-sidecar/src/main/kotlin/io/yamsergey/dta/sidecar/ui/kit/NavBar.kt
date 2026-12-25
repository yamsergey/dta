package io.yamsergey.dta.sidecar.ui.kit

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * The Material 3 navigation bar: 80 dp, no divider, a 64x32 pill behind the icon of the selected item, the label in 12 sp
 * Medium. The pill is filled with the accent container and its icon is in the colour on it; the selected label is in the
 * text colour, the others muted.
 */
class NavBar(private val ui: Ui, items: List<Item>, private val onPick: (Int) -> Unit) {
    class Item(val icon: Int, val label: String)

    private class Slot(val pill: FrameLayout, val icon: ImageView, val label: TextView)

    private val slots = ArrayList<Slot>()

    val view: LinearLayout = LinearLayout(ui.context).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(ui.bar)
        minimumHeight = ui.dp(80)
        items.forEachIndexed { i, item ->
            val icon = ImageView(context).apply { setImageResource(item.icon) }
            val pill = FrameLayout(context).apply { addView(icon, FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER)) }
            val label = ui.label(item.label, 12f, ui.muted, bold = true, lines = 1).apply { gravity = Gravity.CENTER }
            slots += Slot(pill, icon, label)
            val slot = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, ui.dp(12), 0, ui.dp(16))
                contentDescription = item.label
                setOnClickListener { onPick(i) }
                addView(pill, LinearLayout.LayoutParams(ui.dp(64), ui.dp(32)))
                addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(4) })
            }
            addView(slot, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
    }

    fun select(index: Int) {
        slots.forEachIndexed { i, s ->
            val on = i == index
            s.pill.background = if (on) ui.rounded(ui.container, 16) else null
            s.icon.setColorFilter(if (on) ui.onContainer else ui.muted)
            s.label.setTextColor(if (on) ui.text else ui.muted)
            (s.pill.parent as View).isSelected = on
            // The press of the whole item: a ripple on the pill's shape.
            (s.pill.parent as View).background = ui.pressable(0, 16)
        }
    }
}
