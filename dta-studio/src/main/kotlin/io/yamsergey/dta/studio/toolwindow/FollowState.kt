package io.yamsergey.dta.studio.toolwindow

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * Draws [state] as it changes, at most once [every] ms: a StateFlow keeps only the latest (SC-002). What is drawn is the
 * state of the moment the UI turn comes ([onUi]), not the one that woke the loop: a click handled meanwhile must not be
 * undone by an older selection. The next turn waits for a state unlike what is [drawn] (DELTA14): a collector compares
 * with what it last received, and would miss a return to that from a newer state drawn in its place.
 */
internal suspend fun <T> followState(state: StateFlow<T>, drawn: () -> T, every: Long, onUi: suspend (() -> Unit) -> Unit, draw: (T) -> Unit) {
    while (true) {
        onUi { draw(state.value) }
        delay(every)
        state.first { it != drawn() }
    }
}
