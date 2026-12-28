package io.yamsergey.dta.studio.toolwindow

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals

class FollowStateTest {
    /**
     * DELTA14: the footer stayed "Loading…": the draw took a newer, passing state than the one that woke it, and the state
     * then came back to that one, which a collector takes as no change.
     */
    @Test
    fun `a state that returns to what woke the last draw is drawn again`() = runBlocking<Unit> {
        val state = MutableStateFlow("listed")
        val drawn = MutableStateFlow("")
        var turns = 0
        val loop = launch {
            followState(state, { drawn.value }, 10, onUi = { block ->
                // The second turn: a new query started a reload before the UI thread came to draw.
                if (++turns == 2) state.value = "loading"
                block()
                // ...and it was answered with the same page before the loop looked again.
                if (turns == 2) state.value = "empty"
            }, draw = { drawn.value = it })
        }
        drawn.first { it == "listed" }
        state.value = "empty"
        withTimeoutOrNull(2_000) { drawn.first { it == "loading" } }
        val last = withTimeoutOrNull(2_000) { drawn.first { it == "empty" } } ?: drawn.value
        loop.cancel()
        assertEquals("empty", last)
    }
}
