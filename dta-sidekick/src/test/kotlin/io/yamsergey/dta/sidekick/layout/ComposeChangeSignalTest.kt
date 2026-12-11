package io.yamsergey.dta.sidekick.layout

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.ComposeCompilerApi
import androidx.compose.runtime.Composer
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import io.yamsergey.dta.sidekick.layout.compose.ComposeChangeCounter
import io.yamsergey.dta.sidekick.layout.compose.RecomposerReader
import io.yamsergey.dta.sidekick.layout.compose.RecomposerReading
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** D-184: Compose signal = a Recomposer applied changes; snapshot writes alone are not a change. */
class ComposeChangeSignalTest {

    @Test
    fun `no mark while the change count stays, a mark when it moves`() {
        var reading: RecomposerReading? = RecomposerReading(1, 10)
        val counter = ComposeChangeCounter { reading }
        assertFalse(counter.poll(), "the first poll is only the baseline")
        assertFalse(counter.poll(), "same count, no change")
        reading = RecomposerReading(1, 11)
        assertTrue(counter.poll(), "count moved")
        assertFalse(counter.poll(), "and settled again")
    }

    @Test
    fun `a recomposer coming or going marks, no reading never does`() {
        var reading: RecomposerReading? = RecomposerReading(1, 10)
        val counter = ComposeChangeCounter { reading }
        counter.poll()
        reading = RecomposerReading(2, 10)
        assertTrue(counter.poll(), "a new recomposer with the same sum")
        reading = null
        assertFalse(counter.poll(), "nothing readable")
        reading = RecomposerReading(2, 10)
        assertFalse(counter.poll(), "back to the same state after a gap")
    }

    @Test
    fun `a state written but read by nobody in composition does not mark, one read in composition does`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(scope.coroutineContext)
        try {
            scope.launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
            val readInComposition = mutableIntStateOf(0)
            val readOnlyInDraw = mutableIntStateOf(0)
            val composition = Composition(UnitApplier, recomposer)
            setContent(composition) { readInComposition.intValue }
            settle(clock)

            val counter = ComposeChangeCounter { RecomposerReader.read() }
            assertNotNull(RecomposerReader.read(), "the running recomposer is visible")
            counter.poll()

            repeat(5) { readOnlyInDraw.intValue++; Snapshot.sendApplyNotifications(); settle(clock) }
            assertFalse(counter.poll(), "writes nobody composed on recompose nothing")

            readInComposition.intValue++
            Snapshot.sendApplyNotifications()
            settle(clock)
            assertTrue(counter.poll(), "a state read in composition recomposed")
            composition.dispose()
        } finally {
            recomposer.cancel()
            scope.cancel()
        }
    }

    /**
     * This module has no Compose compiler plugin, so a composable is written by hand: a restart
     * group (what the compiler emits) whose state reads are tracked, passed to setContent as the
     * Function2<Composer, Int, Unit> a `@Composable () -> Unit` compiles to.
     */
    @OptIn(ComposeCompilerApi::class)
    private fun setContent(composition: Composition, reads: () -> Int) {
        lateinit var body: (Composer, Int) -> Unit
        body = { c, _ ->
            c.startRestartGroup(4242)
            val value = reads()
            // A node whose property is written from the state read above: what makes a
            // recomposition an "applied change" (a recomposition emitting nothing is not one).
            c.startNode()
            if (c.inserting) c.createNode { } else c.useNode()
            c.apply<Int, Unit>(value) { }
            c.endNode()
            c.endRestartGroup()?.updateScope { c2, _ -> body(c2, 0) }
        }
        Composition::class.java.getMethod("setContent", Function2::class.java).invoke(composition, body)
    }

    private fun settle(clock: BroadcastFrameClock) {
        repeat(5) { clock.sendFrame(System.nanoTime()); Thread.sleep(40) }
    }

    private object UnitApplier : androidx.compose.runtime.AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) {}
        override fun insertBottomUp(index: Int, instance: Unit) {}
        override fun remove(index: Int, count: Int) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun onClear() {}
    }
}
