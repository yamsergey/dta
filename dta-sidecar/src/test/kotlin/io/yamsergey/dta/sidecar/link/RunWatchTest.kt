package io.yamsergey.dta.sidecar.link

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The app restarted or reinstalled while the sidecar was open: a new run, said on screen (FR-080 edge case). */
class RunWatchTest {
    private var mark: Int? = null
    private fun watch() = RunWatch({ mark }, { mark = it })

    @Test
    fun `the first run and the same run again are no change`() {
        val w = watch()
        w.onStart()
        w.onRunning(100)
        w.onRunning(100)
        assertFalse(w.changed)
    }

    @Test
    fun `another process id while open is a new run, until the sidecar leaves the screen`() {
        val w = watch()
        w.onStart()
        w.onRunning(100)
        w.onRunning(200)
        assertTrue(w.changed)
        w.onStop()
        assertFalse(w.changed)
    }

    @Test
    fun `an app restarted while the sidecar was behind it is said on return`() {
        val w = watch()
        w.onStart()
        w.onRunning(100)
        w.onStop()
        w.onStart()
        w.onRunning(200)
        assertTrue(w.changed)
    }

    @Test
    fun `a reinstall kills the open sidecar too and the next one still says it`() {
        watch().also { it.onStart(); it.onRunning(100) }
        val next = watch()
        next.onStart()
        next.onRunning(200)
        assertTrue(next.changed)
    }

    @Test
    fun `a sidecar that was left normally says nothing when opened later`() {
        watch().also { it.onStart(); it.onRunning(100); it.onStop() }
        assertNull(mark)
        val next = watch()
        next.onStart()
        next.onRunning(200)
        assertFalse(next.changed)
        assertEquals(200, mark)
    }

    @Test
    fun `the line can be dismissed, and another new run says it again`() {
        val w = watch()
        w.onStart()
        w.onRunning(100)
        w.onRunning(200)
        w.dismiss()
        assertFalse(w.changed)
        w.onRunning(200)
        assertFalse(w.changed, "the same run stays dismissed")
        w.onRunning(300)
        assertTrue(w.changed)
    }
}
