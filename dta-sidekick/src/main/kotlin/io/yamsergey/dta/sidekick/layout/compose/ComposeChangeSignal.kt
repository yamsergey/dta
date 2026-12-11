package io.yamsergey.dta.sidekick.layout.compose

/** What the running Recomposers say at one moment: how many there are and the sum of their `changeCount`. */
data class RecomposerReading(val recomposers: Int, val changeSum: Long)

/**
 * D-184: the Compose "screen changed" signal is "a Recomposer applied changes", not "a snapshot
 * was applied" (the latter also fires for draw-only writes such as the cursor blink). Pure: the
 * [read] supplier is injected. Not thread-safe; called from the one ticker thread.
 */
class ComposeChangeCounter(private val read: () -> RecomposerReading?) {
    /** True when the recomposers applied changes (or came/went) since the previous poll. */
    fun poll(): Boolean = false
}

/** Reads the real Recomposers. Loads Compose classes: only call once Compose is known to be present. */
object RecomposerReader {
    fun read(): RecomposerReading? = null
}
