package io.yamsergey.dta.sidecar.bridge

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The bridge's capture flow (feature 081, bridge contract): capture once when the app is on screen, store, bring the sidecar back. */
class CaptureCoordinatorTest {
    private val dir: File = Files.createTempDirectory("dta-captures").toFile()
    private val store = CaptureStore(dir, keep = 5)
    private var now = 1_000L
    private val started = ArrayList<String>()
    private var captures = 0
    private var capturer: () -> Captured = { captures++; Captured(treeJson = """{"tree":$captures}""", png = byteArrayOf(1, 2, 3), activity = "com.example.Main", error = null) }

    /** Timers the test fires by hand; work runs inline. */
    private class Timers {
        class Entry(val at: Long, val task: Runnable) { var cancelled = false }
        val entries = ArrayList<Entry>()
    }
    private val timers = Timers()

    private var blocked: String? = null
    private var front = Front(null, null)
    private val coordinator = CaptureCoordinator(
        blocked = { blocked },
        front = { front },
        capturer = { capturer() },
        store = store,
        start = { started += it },
        schedule = { delay, task -> val e = Timers.Entry(now + delay, task); timers.entries += e; AutoCloseable { e.cancelled = true } },
        clock = { now },
        work = { it.run() },
    )

    private fun advance(ms: Long) {
        now += ms
        timers.entries.filter { !it.cancelled && it.at <= now }.forEach { it.cancelled = true; it.task.run() }
    }

    @AfterTest fun clean() { dir.deleteRecursively() }

    @Test
    fun `captures once when a drawn activity is shown, stores it and asks to start the sidecar with the id`() {
        assertTrue(coordinator.captureWhenShown())
        assertEquals(0, captures)
        coordinator.onActivityShown("com.example.Main")
        assertEquals(1, captures)
        assertEquals(1, started.size)
        val meta = assertNotNull(store.meta(started.single()))
        assertEquals("com.example.Main", meta.activity)
        assertNull(meta.error)
        assertEquals("""{"tree":1}""", store.tree(meta.id))
        assertEquals(listOf<Byte>(1, 2, 3), store.png(meta.id)?.readBytes()?.toList())
        coordinator.onActivityShown("com.example.Main")
        assertEquals(1, captures, "a second shown activity with nothing pending captures nothing")
    }

    @Test
    fun `a second ask while one is pending is the same one`() {
        coordinator.captureWhenShown()
        coordinator.captureWhenShown()
        coordinator.onActivityShown("A")
        assertEquals(1, captures)
        assertEquals(1, started.size)
    }

    @Test
    fun `nothing shown within 10 s is stored as a stated failure and the sidecar is still started`() {
        coordinator.captureWhenShown()
        advance(9_999)
        assertEquals(0, started.size)
        advance(1)
        assertEquals(1, started.size)
        val meta = assertNotNull(store.meta(started.single()))
        assertNotNull(meta.error)
        assertTrue(meta.error!!.contains("10 s"), meta.error)
        assertNull(store.tree(meta.id))
        // The late activity does not capture after the timeout.
        coordinator.onActivityShown("A")
        assertEquals(0, captures)
    }

    @Test
    fun `an app that is in front under a system dialog is said to be, not said to be missing`() {
        blocked = "A system dialog is over Shop: answer it, then Capture"
        coordinator.captureWhenShown()
        advance(10_000)
        assertEquals("A system dialog is over Shop: answer it, then Capture", store.meta(started.single())?.error)
    }

    @Test
    fun `an activity that is started and not resumed is one with something over it`() {
        val seen = ActivitiesSeen<String>()
        assertFalse(seen.covered())
        seen.started("A"); seen.resumed("A")
        assertFalse(seen.covered())
        seen.paused("A")
        assertTrue(seen.covered())
        seen.stopped("A")
        assertFalse(seen.covered())
        // A dialog-themed activity of the app itself over another: the top one is resumed.
        seen.started("A"); seen.started("B"); seen.resumed("B")
        assertFalse(seen.covered())
    }

    @Test
    fun `a shown activity cancels the timeout`() {
        coordinator.captureWhenShown()
        coordinator.onActivityShown("A")
        advance(20_000)
        assertEquals(1, started.size)
        assertNull(store.meta(started.single())?.error)
    }

    @Test
    fun `a capture that fails is stored with the reason and the sidecar is started`() {
        capturer = { Captured(treeJson = null, png = null, activity = null, error = "The app did not answer in time") }
        coordinator.captureWhenShown()
        coordinator.onActivityShown("A")
        assertEquals("The app did not answer in time", store.meta(started.single())?.error)
    }

    @Test
    fun `capture now answers the id without starting the sidecar, and keeps a failure for Layout`() {
        val ok = coordinator.captureNow()
        assertNotNull(ok.id)
        assertNull(ok.error)
        assertTrue(started.isEmpty())
        assertEquals(1, store.list().size)
        capturer = { Captured(null, null, null, "no window") }
        val failed = coordinator.captureNow()
        assertEquals("no window", failed.error)
        assertEquals("no window", store.meta(failed.id!!)!!.error, "kept, so Layout states it")
    }

    @Test
    fun `what was in front is said by name where Android tells it`() {
        fun said(screenOn: Boolean = true, locked: Boolean = false, visible: Boolean = true, covered: Boolean = false) = front("Shop", screenOn, locked, visible, covered)
        assertEquals(Front(null, null), said())
        assertEquals("The screen was off, so Shop's screen was not captured.", said(screenOn = false, visible = false).absent)
        assertEquals("The lock screen was in front, so Shop's screen was not captured. Unlock the phone, then Capture.", said(locked = true, visible = false).absent)
        assertEquals(
            "Another app or the home screen was in front, not Shop, so its screen was not captured. Android does not tell an app which one. Open Shop, then Capture.",
            said(visible = false).absent,
        )
        assertEquals("A system dialog (a permission request, for instance) was over Shop: it is not in the picture or the tree.", said(covered = true).over)
        assertNull(said(covered = true).absent)
        assertNull(said(locked = true).absent, "an activity shown over the lock screen is the app in front")
    }

    @Test
    fun `capture now with another screen in front stores the reason and no tree`() {
        front = Front("The lock screen was in front.", null)
        val r = coordinator.captureNow()
        assertEquals("The lock screen was in front.", r.error)
        val meta = store.meta(r.id!!)!!
        assertEquals("The lock screen was in front.", meta.error)
        assertNull(store.tree(meta.id))
    }

    @Test
    fun `capture now under a system dialog keeps the tree and says the dialog is not in it`() {
        front = Front(null, "A system dialog was over Shop.")
        val r = coordinator.captureNow()
        assertNull(r.error)
        assertEquals("A system dialog was over Shop.", store.meta(r.id!!)!!.note)
    }

    @Test
    fun `the last 5 captures are kept and the older ones deleted, stated`() {
        repeat(7) { now += 10; coordinator.captureNow() }
        val kept = store.list()
        assertEquals(5, kept.size)
        assertEquals(2, store.deleted, "the store says how many it deleted")
        assertEquals(2, CaptureStore(dir).deleted, "and so does the sidecar's process, which reads the same files")
        assertEquals(kept.map { it.id }.sortedDescending(), kept.map { it.id }, "newest first")
        assertEquals(5, dir.listFiles { f -> f.isDirectory }!!.size, "no files of deleted captures remain")
    }
}
