package io.yamsergey.dta.sidekick.layout

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 057: the screen signal's lease and coalescing, deviceless. */
class ScreenSignalTest {
    private var now = 1_000L
    private val core = ScreenSignalCore(clock = { now })

    @Test
    fun `a lease arms the watch, renews it, and ends it`() {
        assertTrue(core.lease(10_000), "the first lease arms it")
        assertTrue(core.leased)
        now += 9_000
        assertFalse(core.lease(10_000), "a renewal does not arm it again")
        now += 9_000
        assertTrue(core.leased, "renewed")
        now += 2_000
        assertFalse(core.leased, "expired")
    }

    @Test
    fun `a lease is capped and zero stops it`() {
        core.lease(600_000)
        assertEquals(now + 30_000, core.until)
        core.lease(0)
        assertFalse(core.leased)
    }

    @Test
    fun `changes coalesce into one notice per half second`() {
        core.lease(10_000)
        core.mark(ScreenSignalCore.Reason.LAYOUT)
        core.mark(ScreenSignalCore.Reason.COMPOSE)
        val first = core.tick()
        assertEquals(listOf("layout", "compose"), first?.reasons)
        assertEquals(now, first?.at)
        core.mark(ScreenSignalCore.Reason.WINDOWS)
        now += 200
        assertNull(core.tick(), "too soon after the last notice")
        now += 300
        assertEquals(listOf("windows"), core.tick()?.reasons, "kept until it may be sent")
        now += 600
        assertNull(core.tick(), "nothing changed")
    }

    @Test
    fun `nothing is marked or sent without a lease`() {
        core.mark(ScreenSignalCore.Reason.LAYOUT)
        core.lease(10_000)
        assertNull(core.tick(), "a mark before the lease is not a change seen while watching")
        now += 11_000
        core.mark(ScreenSignalCore.Reason.LAYOUT)
        assertNull(core.tick(), "expired")
    }

    // D-307 (lead, 2026-12-17): `at` is the time of the latest change in the notice, not the time the ticker sent it (it goes out up to
    // half a second and a tick later): the plugin compares it with the capture's look on the same clock.
    @Test
    fun `a notice is stamped with the latest change in it, not with the moment it is sent`() {
        core.lease(10_000)
        core.mark(ScreenSignalCore.Reason.LAYOUT, at = 1_100)
        core.mark(ScreenSignalCore.Reason.COMPOSE, at = 1_300)
        now = 1_700
        val notice = core.tick()
        assertEquals(listOf("layout", "compose"), notice?.reasons)
        assertEquals(1_300L, notice?.at)
    }

    @Test
    fun `a change found late is stamped when it was seen to be there, at or before the look`() {
        core.lease(10_000)
        // the capture looks at 1 400 and, just before, scans the windows once: what it finds is stamped 1 390
        core.mark(ScreenSignalCore.Reason.WINDOWS, at = 1_390)
        now = 1_900
        assertEquals(1_390L, core.tick()?.at)
    }

    @Test
    fun `a look does not swallow what the plugin has not seen`() {
        core.lease(10_000)
        core.mark(ScreenSignalCore.Reason.LAYOUT, at = 1_050)
        // another client's capture settles the roots and the Compose count: it only adds marks
        core.mark(ScreenSignalCore.Reason.WINDOWS, at = 1_200)
        now = 1_700
        val notice = core.tick()
        assertEquals(listOf("layout", "windows"), notice?.reasons)
        assertEquals(1_200L, notice?.at)
    }

    @Test
    fun `a notice never carries a time older than a change whose bit it takes`() {
        val stamp = java.util.concurrent.atomic.AtomicLong(1_000)
        var time = 0L
        val raced = ScreenSignalCore(clock = { time })
        time = 1; raced.lease(1_000_000)
        val reasons = ScreenSignalCore.Reason.entries
        val marked = java.util.concurrent.ConcurrentHashMap<ScreenSignalCore.Reason, Long>()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        // Every reason is marked at least once before the race starts: on a loaded machine the marker thread can start after
        // the whole loop below has run (found by running this test under CPU load: "windows: marked null", 2 runs of 10).
        val everyReasonMarked = java.util.concurrent.CountDownLatch(1)
        val marker = Thread {
            var i = 0
            while (!stop.get()) {
                val r = reasons[i++ % reasons.size]
                val at = stamp.incrementAndGet()
                raced.mark(r, at)
                marked.merge(r, at, ::maxOf)
                if (i == reasons.size) everyReasonMarked.countDown()
            }
        }
        marker.start()
        assertTrue(everyReasonMarked.await(10, java.util.concurrent.TimeUnit.SECONDS), "the marker thread did not run")
        val notices = ArrayList<io.yamsergey.dta.protocol.layout.LayoutChanged>()
        repeat(30_000) { time += 600; raced.lease(10_000); raced.tick()?.let(notices::add) }
        stop.set(true); marker.join()
        time += 600; raced.lease(10_000); raced.tick()?.let(notices::add)
        // bits and time are taken together: for each reason, the latest mark is at or before the time of the last notice that carries it
        reasons.forEach { r ->
            val last = notices.lastOrNull { r.label in it.reasons }?.at
            assertTrue(last != null && last >= (marked[r] ?: 0L), "${r.label}: marked ${marked[r]}, last notice with it at $last")
        }
        // and a notice's time is the stamp of a mark: never newer than the newest mark when it was taken
        assertTrue(notices.all { it.at <= stamp.get() })
    }
}
