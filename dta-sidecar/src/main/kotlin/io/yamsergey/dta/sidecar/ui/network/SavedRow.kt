package io.yamsergey.dta.sidecar.ui.network

import android.content.Context
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import io.yamsergey.dta.sidecar.R
import io.yamsergey.dta.sidecar.ui.Ui
import io.yamsergey.dta.sidecar.ui.kit.FlowLayout
import java.util.TimeZone

/**
 * The row "From your computer" (feature 081 FR-014, approved mockup): the saved filters the computer synced, a chip each
 * (monospace, tertiary container, a check mark when on, struck through when off on this phone), "synced HH:MM" on the
 * right of the title, and the note that a tap changes this phone only. Hidden when no computer ever synced a filter.
 */
class SavedRow(private val context: Context, private val ui: Ui, private val onToggle: (String) -> Unit) {
    private val title = ui.label(context.getString(R.string.dta_sidecar_saved_title), 12f, ui.muted, bold = true)
    private val synced = ui.label("", 12f, ui.muted)
    private val flow = FlowLayout(context, ui.dp(8), ui.dp(8))
    private val note = ui.note(context.getString(R.string.dta_sidecar_saved_off_note))
    private var shown: String? = null

    val view: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(4))
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(synced)
        }
        addView(head, ui.matchWidth())
        addView(flow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(8)) })
        addView(note, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(8)) })
    }

    /** Draws [state]; the chips are rebuilt only when they changed. */
    fun render(state: SavedChips.View?, zone: TimeZone = TimeZone.getDefault()) {
        if (state == null) { view.visibility = View.GONE; shown = null; return }
        view.visibility = View.VISIBLE
        synced.text = state.syncedLabel(zone).orEmpty()
        note.visibility = if (state.offHere > 0) View.VISIBLE else View.GONE
        val signature = state.chips.joinToString("|") { "${it.word}/${it.on}/${it.problem}" }
        if (signature == shown) return
        shown = signature
        flow.removeAllViews()
        state.chips.forEach { flow.addView(chip(it)) }
        // As high as the chips now are, at once: a tap must not wait for the next frame (D-400).
        if (flow.width > 0) {
            flow.measure(View.MeasureSpec.makeMeasureSpec(flow.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            flow.layout(flow.left, flow.top, flow.right, flow.top + flow.measuredHeight)
        }
    }

    private fun chip(c: SavedChips.Chip): TextView {
        val ink = when { c.problem != null -> ui.error; c.on -> ui.onTertiaryContainer; else -> ui.muted }
        val text = if (c.problem != null) "${c.word} · ${c.problem.substringAfter(": ")}" else c.word
        return ui.label(text, 12f, ink, mono = true).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(if (c.on) 8 else 12), 0, ui.dp(12), 0)
            minHeight = ui.chipHeight
            background = if (c.on) ui.pressable(ui.tertiaryContainer, 8) else ui.pressable(0, 8, if (c.problem != null) ui.error else ui.outline)
            if (c.on) {
                setCompoundDrawablesRelative(ui.icon(R.drawable.dta_sidecar_ic_check, ui.onTertiaryContainer, 18), null, null, null)
                compoundDrawablePadding = ui.dp(8)
            }
            if (!c.on && c.problem == null) { paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG; alpha = 0.75f }
            isClickable = true
            contentDescription = (if (c.problem != null) "${c.word}, not applied: ${c.problem}" else "${c.word}, ${if (c.on) "on" else "off on this phone"}")
            isSelected = c.on
            if (c.problem == null) setOnClickListener { onToggle(c.word) }
        }
    }
}
