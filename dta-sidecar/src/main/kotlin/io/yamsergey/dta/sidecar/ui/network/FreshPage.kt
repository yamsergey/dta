package io.yamsergey.dta.sidecar.ui.network

/**
 * Puts a page that was drawn again into its frame: [add] replaces the old one, [layOut] gives the new one the frame's
 * [width] and [height] at once. Left to the next frame the page has no size until then, and a finger that lands first
 * finds nothing under it: the tap is lost (D-400; a few hundred rows make that moment long). A frame that has no size
 * yet ([width] or [height] 0) is left to the next frame.
 */
fun putPage(width: Int, height: Int, add: () -> Unit, layOut: (width: Int, height: Int) -> Unit) {
    add()
    if (width > 0 && height > 0) layOut(width, height)
}
