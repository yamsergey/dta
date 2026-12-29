package io.yamsergey.dta.sidecar.ui

import io.yamsergey.dta.sidecar.R

/** The four sections of the bottom bar, in order. [screen] is the word shortcuts and intents use. */
enum class Section(val screen: String, val title: Int, val icon: Int) {
    NETWORK("network", R.string.dta_sidecar_section_network, R.drawable.dta_sidecar_ic_network),
    DATA("data", R.string.dta_sidecar_section_data, R.drawable.dta_sidecar_ic_data),
    VIEWMODELS("viewmodels", R.string.dta_sidecar_section_viewmodels, R.drawable.dta_sidecar_ic_viewmodels),
    LAYOUT("layout", R.string.dta_sidecar_section_layout, R.drawable.dta_sidecar_ic_layout),
    ;

    companion object {
        /** The section a shortcut or intent names: "capture" opens Layout (the capture flow starts there), "rules" opens Network (the rules bar). */
        fun of(screen: String?): Section? = when (screen) {
            null -> null
            "capture" -> LAYOUT
            "rules" -> NETWORK
            else -> entries.firstOrNull { it.screen == screen }
        }
    }
}

/**
 * What of a section's kept screen a shortcut or a notification action takes over: the Network list and the Layout capture,
 * nothing that was opened over them.
 */
internal fun atTop(kept: Any?): Any? = when (kept) {
    is io.yamsergey.dta.sidecar.ui.network.NetworkScreen.Kept -> kept.listOnly()
    is io.yamsergey.dta.sidecar.ui.layout.LayoutScreen.Kept -> kept
    else -> null
}

/**
 * The "Capture screen" shortcut asks for a capture, as the Capture button does (the app is not on screen then), once: not
 * again when the activity is made again, nor when its task is opened from Recents with the same intent.
 */
fun asksForCapture(screen: String?, restored: Boolean, fromRecents: Boolean): Boolean = screen == "capture" && !restored && !fromRecents

/** Where the list and the detail sit: side by side from [TWO_PANE_DP] wide, one at a time below. */
object Frame {
    const val TWO_PANE_DP = 600

    fun twoPane(widthDp: Int): Boolean = widthDp >= TWO_PANE_DP
}
