package io.yamsergey.dta.present.layout

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 057 (US2): when Auto captures, and what the line says. */
class RefreshPolicyTest {
    private fun auto() = RefreshPolicy().apply { mode = RefreshPolicy.Mode.AUTO; shown = true; signal = RefreshPolicy.Signal.WATCHING; captureStarted(0); captureDone(100, 30) }

    @Test
    fun `one capture after half a second of quiet`() {
        val p = auto()
        assertNull(p.due(1_500), "nothing changed")
        p.changed(2_000, listOf("layout"))
        p.changed(2_200, listOf("compose"))
        assertEquals(2_700, p.due(2_300))
    }

    @Test
    fun `at least a second between captures`() {
        val p = auto()
        p.captureStarted(5_000); p.captureDone(5_040, 30)
        p.changed(5_100, listOf("layout"))
        assertEquals(6_040, p.due(5_200), "a second after the last capture ended")
    }

    @Test
    fun `never two at a time, and not while hidden, in front or manual`() {
        val p = auto()
        p.changed(2_000, listOf("layout"))
        p.captureStarted(2_500)
        assertNull(p.due(2_600), "one in flight")
        p.captureFailed(2_700)
        p.shown = false
        assertNull(p.due(2_600))
        p.shown = true
        p.inFront = "com.android.permissioncontroller"
        assertNull(p.due(2_600))
        assertTrue(p.line(2_600).first.startsWith("Paused while com.android.permissioncontroller is in front"))
        p.inFront = null
        p.mode = RefreshPolicy.Mode.MANUAL
        assertNull(p.due(2_600))
    }

    @Test
    fun `slow captures double the gap up to eight seconds, a fast one resets it`() {
        val p = auto()
        repeat(5) { p.captureStarted(0); p.captureDone(0, 250) }
        assertEquals(8_000, p.gapMs)
        assertTrue(p.line(0).first.startsWith("Captures are slow (250 ms"), p.line(0).first)
        p.captureStarted(0); p.captureDone(0, 20)
        assertEquals(1_000, p.gapMs)
    }

    // D-283 (lead decision 2026-12-14): every new Auto run starts the slow back-off at the beginning (1 s, then doubling),
    // whatever slow captures a Manual stretch took by hand before.
    @Test
    fun `a new Auto run after Manual starts the slow gap over`() {
        val p = auto()
        repeat(5) { p.captureStarted(0); p.captureDone(0, 600) }
        assertEquals(8_000, p.gapMs)
        p.mode = RefreshPolicy.Mode.MANUAL
        p.captureStarted(0); p.captureDone(0, 600)
        p.mode = RefreshPolicy.Mode.AUTO
        assertEquals(1_000, p.gapMs)
        p.captureStarted(0); p.captureDone(0, 600)
        assertEquals(2_000, p.gapMs)
        p.captureStarted(0); p.captureDone(0, 600)
        assertEquals(4_000, p.gapMs)
    }

    // D-197 (057 decision 3): a failed (slow) capture doubles the gap; the line never names a main-thread time under 100 ms or "null".
    @Test
    fun `a failed capture states the wait without a main-thread time under the threshold`() {
        val first = auto()
        first.captureStarted(0); first.captureFailed(0, slow = true)
        val l1 = first.line(0).first
        assertTrue(l1.contains("2.0 s") && !l1.contains("null") && !l1.contains(" ms"), l1)
        val fast = auto()
        fast.captureStarted(0); fast.captureDone(0, 30)
        fast.captureStarted(1); fast.captureFailed(1, slow = true)
        val l2 = fast.line(1).first
        assertTrue(l2.contains("2.0 s") && !l2.contains("30 ms") && !l2.contains("null"), l2)
    }

    @Test
    fun `a screen that never settles is captured every three seconds and said`() {
        val p = auto()
        var t = 1_000L
        while (t < 4_200) { p.changed(t, listOf("compose")); t += 100 }
        assertTrue(p.keepsChanging(4_200))
        assertEquals(4_000, p.due(4_200), "not held back for ever by the debounce")
        assertTrue(p.line(4_200).first.startsWith("The screen keeps changing"), p.line(4_200).first)
    }

    @Test
    fun `manual says the screen changed after the capture, without capturing`() {
        val p = RefreshPolicy().apply { shown = true; captureStarted(0); captureDone(10_000, 30) }
        assertEquals("Refresh by hand. Each capture briefly runs on the app's main thread." to false, p.line(10_000))
        p.changed(14_000, listOf("windows"))
        val (text, caveat) = p.line(14_100)
        assertTrue(text.startsWith("The screen changed 4 s after this capture (windows). Refresh to see it."), text)
        assertTrue(caveat)
        assertNull(p.due(20_000))
    }

    @Test
    fun `an app that cannot report changes is said`() {
        val p = auto().apply { signal = RefreshPolicy.Signal.UNSUPPORTED }
        assertTrue(p.line(0).first.startsWith("Auto cannot follow this app: its DTA is older"))
        p.signal = RefreshPolicy.Signal.NO_DTA
        assertTrue(p.line(0).first.contains("no DTA inside"))
        p.signal = RefreshPolicy.Signal.WATCHING
        assertFalse(p.line(0).second)
    }

    /** 079 US6: while the app is paused by Android nothing is captured, Auto or not; the line says why. */
    @Test
    fun `a paused app stops Auto and is said`() {
        val p = auto()
        p.changed(1_000, listOf("windows"))
        assertEquals(true, p.due(5_000) != null)
        p.signal = RefreshPolicy.Signal.PAUSED
        assertNull(p.due(5_000))
        val (text, caveat) = p.line(5_000)
        assertEquals("Auto is stopped while the app is paused by Android in the background; it follows the app again when you open it.", text)
        assertTrue(caveat)
        p.mode = RefreshPolicy.Mode.MANUAL
        assertTrue(p.line(5_000).first.contains("paused by Android in the background"))
        p.mode = RefreshPolicy.Mode.AUTO
        p.signal = RefreshPolicy.Signal.WATCHING
        assertEquals(true, p.due(5_000) != null, "when the app is open again the change is still owed")
    }

    /** The Auto loop as the controller runs it: the signal arrives every [tickMs], a due capture runs [captureMs]; a fake clock. */
    private class Run(val p: RefreshPolicy, val tickMs: Long, val captureMs: Long) {
        val starts = mutableListOf<Long>()
        val ends = mutableListOf<Long>()
        val lines = mutableListOf<String>()
        fun play(fromMs: Long, toMs: Long) {
            var inFlightUntil = -1L
            var t = fromMs
            while (t <= toMs) {
                if (inFlightUntil in 0..t) { p.captureDone(inFlightUntil, 20); ends += inFlightUntil; inFlightUntil = -1 }
                if ((t - fromMs) % tickMs == 0L) p.changed(t, listOf("compose"))
                val due = if (inFlightUntil < 0) p.due(t) else null
                if (due != null && due <= t) { p.captureStarted(t); starts += t; inFlightUntil = t + captureMs }
                lines += p.line(t).first
                t += 10
            }
        }
    }

    // D-191 (057 FR-004, US2-AS3b): a screen that keeps changing is captured at most once a second, and says so.
    @Test
    fun `a ticking screen is never captured closer than a second and the line says it keeps changing`() {
        val p = RefreshPolicy().apply { mode = RefreshPolicy.Mode.AUTO; shown = true; signal = RefreshPolicy.Signal.WATCHING }
        val run = Run(p, tickMs = 250, captureMs = 40)
        run.play(0, 16_000)
        assertTrue(run.starts.size >= 3, "it does capture: ${run.starts}")
        run.starts.zipWithNext().forEach { (a, b) -> assertTrue(b - a >= 1_000, "gap ${b - a} ms: ${run.starts}") }
        run.ends.zip(run.starts.drop(1)).forEach { (end, next) -> assertTrue(next - end >= 1_000, "end to next start ${next - end} ms") }
        assertTrue(run.lines.any { it.startsWith("The screen keeps changing") }, "never said: ${run.lines.distinct()}")
    }

    @Test
    fun `a signal every 520 ms still counts as a screen that keeps changing`() {
        val p = RefreshPolicy().apply { mode = RefreshPolicy.Mode.AUTO; shown = true; signal = RefreshPolicy.Signal.WATCHING }
        val run = Run(p, tickMs = 520, captureMs = 40)
        run.play(0, 16_000)
        run.starts.zipWithNext().forEach { (a, b) -> assertTrue(b - a >= 1_000, "gap ${b - a} ms: ${run.starts}") }
        assertTrue(run.lines.any { it.startsWith("The screen keeps changing") }, "never said: ${run.lines.distinct()}")
        assertTrue(run.starts.zipWithNext().last().let { (a, b) -> b - a >= 3_000 }, "Auto slows to the steady gap: ${run.starts}")
    }

    @Test
    fun `a screen that settles is not called changing`() {
        val p = RefreshPolicy().apply { mode = RefreshPolicy.Mode.AUTO; shown = true; signal = RefreshPolicy.Signal.WATCHING }
        p.changed(1_000, listOf("layout")); p.changed(1_300, listOf("layout"))
        assertFalse(p.keepsChanging(1_400))
        assertFalse(p.line(2_000).first.startsWith("The screen keeps changing"))
    }

    // D-198 (057 decision 1: the last capture includes a failed one): the gap after a failed capture runs from its end.
    @Test
    fun `the gap after a failed capture counts from its end`() {
        val p = auto()
        p.changed(10_000, listOf("layout"))
        p.captureStarted(10_500)
        val end = 15_500L
        p.captureFailed(end, slow = true)
        p.changed(end + 100, listOf("layout"))
        val due = assertNotNull(p.due(end + 200))
        assertTrue(due >= end + 2_000, "next capture at $due, ${due - end} ms after the failed capture ended (expected >= 2000)")
    }

    // D-307 (057 SC-002, lead decision 2026-12-17): the app's signals and its capture answer carry the device's own time (one clock, elapsedRealtime):
    // the answer says when the device last looked at the screen ([lookedAt]); a signal stamped at or before it is covered by that capture, one
    // stamped after it is a new change - whichever of the two reaches the plugin first.
    private val look = 5_000_000L

    private fun captured(p: RefreshPolicy, lookedAt: Long? = look, arrival: Long = 11_100) { p.captureStarted(10_500); p.captureDone(arrival, 5, lookedAt) }

    @Test
    fun `a change after the last look is a new change, arriving after the answer`() {
        val p = auto(); captured(p)
        p.changed(11_150, listOf("layout"), deviceAt = look + 50)
        assertTrue(p.due(11_200) != null)
    }

    @Test
    fun `a change after the last look is a new change, arriving before the answer`() {
        val p = auto()
        p.captureStarted(10_500)
        p.changed(10_900, listOf("layout"), deviceAt = look + 50)
        p.captureDone(11_100, 5, look)
        assertTrue(p.due(11_200) != null, "the answer must not clear a change it did not look at")
    }

    @Test
    fun `a change before the last look is covered, arriving before or after the answer`() {
        val after = auto(); captured(after)
        after.changed(11_150, listOf("windows"), deviceAt = look - 100)
        assertNull(after.due(11_200))
        val before = auto()
        before.captureStarted(10_500)
        before.changed(10_900, listOf("windows"), deviceAt = look - 100)
        before.captureDone(11_100, 5, look)
        assertNull(before.due(11_200))
        // at the look itself too
        val at = auto(); captured(at)
        at.changed(11_150, listOf("windows"), deviceAt = look)
        assertNull(at.due(11_200))
    }

    @Test
    fun `a device clock minutes off the plugin's changes nothing, both stamps are the device's`() {
        val p = auto(); captured(p, lookedAt = look + 7 * 60_000)
        p.changed(11_150, listOf("layout"), deviceAt = look + 7 * 60_000 + 30)
        assertTrue(p.due(11_200) != null)
        val q = auto(); captured(q, lookedAt = look - 7 * 60_000)
        q.changed(11_150, listOf("layout"), deviceAt = look - 7 * 60_000 - 30)
        assertNull(q.due(11_200))
    }

    @Test
    fun `without the device's look the arrival rule holds as before (a capture by uiautomator)`() {
        val p = auto(); captured(p, lookedAt = null)
        p.changed(11_150, listOf("windows"), deviceAt = look - 100)
        assertTrue(p.due(11_200) != null, "after the answer it counts")
        val q = auto()
        q.captureStarted(10_500)
        q.changed(10_900, listOf("windows"), deviceAt = look - 100)
        q.captureDone(11_100, 5, null)
        assertNull(q.due(11_200), "before the answer it is dropped")
        val r = auto(); captured(r)
        r.changed(11_150, listOf("windows"))
        assertTrue(r.due(11_200) != null, "a signal without a device time counts by its arrival")
    }

    @Test
    fun `manual says the screen changed only for a change after the last look`() {
        val p = RefreshPolicy().apply { mode = RefreshPolicy.Mode.MANUAL; shown = true; signal = RefreshPolicy.Signal.WATCHING }
        p.captureStarted(10_500); p.captureDone(11_100, 5, look)
        p.changed(12_000, listOf("windows"), deviceAt = look - 100)
        assertTrue(!p.line(12_100).first.contains("The screen changed"), p.line(12_100).first)
        p.changed(14_000, listOf("layout"), deviceAt = look + 2_000)
        assertTrue(p.line(14_100).first.contains("The screen changed"), p.line(14_100).first)
    }

    @Test
    fun `a failed capture is tried again after the gap even with no change pending, only in Auto`() {
        val p = auto()
        p.captureStarted(10_000); p.captureFailed(10_400, slow = true)
        assertEquals(10_400 + 2_000, p.due(10_500), "the gap doubled, counted from the failure's end")
        p.captureStarted(12_400); p.captureDone(12_900, 5, look)
        assertNull(p.due(13_000), "a capture that succeeded owes none")
        val manual = RefreshPolicy().apply { mode = RefreshPolicy.Mode.MANUAL; shown = true }
        manual.captureStarted(10_000); manual.captureFailed(10_400, slow = true)
        assertNull(manual.due(10_500))
    }

    @Test
    fun `a failed capture is not tried again while the app cannot be reached or followed`() {
        for (away in listOf(RefreshPolicy.Signal.RECONNECTING, RefreshPolicy.Signal.NO_DTA, RefreshPolicy.Signal.UNSUPPORTED)) {
            val p = auto()
            p.captureStarted(10_000); p.captureFailed(10_400, slow = true)
            p.signal = away
            assertNull(p.due(60_000), "$away: the line says Auto waits or cannot follow, so it asks for nothing")
        }
        val back = auto()
        back.signal = RefreshPolicy.Signal.RECONNECTING
        back.captureStarted(10_000); back.captureFailed(10_400, slow = true)
        back.signal = RefreshPolicy.Signal.WATCHING
        assertEquals(12_400, back.due(10_500), "reachable again: the owed capture is due")
    }
}
