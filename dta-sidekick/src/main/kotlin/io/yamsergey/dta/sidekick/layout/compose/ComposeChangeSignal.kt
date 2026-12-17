package io.yamsergey.dta.sidekick.layout.compose

import androidx.compose.runtime.Recomposer

/** What the running Recomposers say at one moment: how many there are and the sum of their `changeCount`. */
data class RecomposerReading(val recomposers: Int, val changeSum: Long)

/**
 * D-184: the Compose "screen changed" signal is "a Recomposer applied changes", not "a snapshot
 * was applied" (the latter also fires for draw-only writes such as the cursor blink). Pure: the
 * [read] supplier is injected. Not thread-safe; called from the one ticker thread.
 */
class ComposeChangeCounter(private val read: () -> RecomposerReading?) {
    /** True when the recomposers applied changes (or came/went) since the previous poll. */
    @Synchronized
    fun poll(): Boolean {
        val now = read() ?: return false
        val before = last
        last = now
        return before != null && before != now
    }

    private var last: RecomposerReading? = null
}

/** Reads the real Recomposers. Loads Compose classes: only call once Compose is known to be present. */
object RecomposerReader {
    fun read(): RecomposerReading? = try {
        val running = Recomposer.runningRecomposers.value
        RecomposerReading(running.size, running.sumOf { it.changeCount })
    } catch (_: Throwable) {
        null // an app whose Compose lacks the API: no Compose signal, the Views signals stay
    }
}
