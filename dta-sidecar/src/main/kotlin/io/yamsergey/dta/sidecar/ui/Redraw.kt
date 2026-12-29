package io.yamsergey.dta.sidecar.ui

/**
 * Views a screen draws again while it is shown (a live re-read, the link's status said again). Views removed and added
 * have no size until the next frame and a tap on them until then is lost (D-400): they are built again only when what
 * they say changed, and then laid out at once ([layOut]). Main thread only.
 */
class Redraw(private val layOut: () -> Unit) {
    private var drawn: Any? = UNDRAWN

    fun of(content: Any?, draw: () -> Unit) {
        if (content == drawn) return
        drawn = content
        draw()
        layOut()
    }

    private companion object { val UNDRAWN = Any() }
}
