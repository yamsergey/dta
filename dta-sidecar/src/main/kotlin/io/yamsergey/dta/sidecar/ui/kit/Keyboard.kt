package io.yamsergey.dta.sidecar.ui.kit

/**
 * How far up a bottom-aligned window has to lift its content: what a keyboard of height [keyboard] at the bottom of the
 * screen covers of a window ending at [windowBottom]. 0 when the system already resized or moved the window clear of it.
 */
fun keyboardOverlap(windowBottom: Int, screenBottom: Int, keyboard: Int): Int = (windowBottom - (screenBottom - keyboard)).coerceIn(0, keyboard)
