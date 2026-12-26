package io.yamsergey.dta.sidecar.link

import kotlin.test.Test
import kotlin.test.assertEquals

/** The helper that binds the app's keep-alive service while a sidecar screen is visible (FR-002). */
class KeepAliveTest {
    private class FakeBinding : Binding {
        var binds = 0
        var unbinds = 0
        val deaths = ArrayList<() -> Unit>()
        override fun bind(onDead: () -> Unit): Boolean { binds++; deaths += onDead; return true }
        override fun unbind() { unbinds++ }
    }

    /** The main process as the system lists it: null when there is none. */
    private var main: Int? = null
    private val binding = FakeBinding()
    private val keep = KeepAlive(binding) { main }

    @Test
    fun `a visible screen binds when the main process is alive`() {
        main = 100
        keep.onStart()
        assertEquals(1, binding.binds)
    }

    @Test
    fun `a closed app is never started by binding`() {
        keep.onStart()
        assertEquals(0, binding.binds)
    }

    @Test
    fun `the screen stopping unbinds`() {
        main = 100
        keep.onStart()
        keep.onStop()
        assertEquals(1, binding.unbinds)
    }

    @Test
    fun `no double bind and no unbind without a bind`() {
        main = 100
        keep.onStop()
        assertEquals(0, binding.unbinds)
        keep.onStart(); keep.onStart(); keep.refresh()
        assertEquals(1, binding.binds)
        keep.onStop(); keep.onStop()
        assertEquals(1, binding.unbinds)
    }

    @Test
    fun `an app that starts while the screen is visible is bound on the next hello`() {
        keep.onStart()
        assertEquals(0, binding.binds)
        main = 100
        keep.refresh()
        assertEquals(1, binding.binds)
    }

    @Test
    fun `refresh when no screen is visible binds nothing`() {
        main = 100
        keep.refresh()
        assertEquals(0, binding.binds)
    }

    @Test
    fun `a screen shown again after stopping binds again`() {
        main = 100
        keep.onStart(); keep.onStop(); keep.onStart()
        assertEquals(2, binding.binds)
    }

    @Test
    fun `an app that died while bound is unbound on refresh and bound again when it returns`() {
        main = 100
        keep.onStart()
        main = null
        keep.refresh()
        assertEquals(1, binding.unbinds)
        main = 101
        keep.refresh()
        assertEquals(2, binding.binds)
    }

    @Test
    fun `a bound process that dies is let go at once, so the system does not restart it for the binding`() {
        main = 100
        keep.onStart()
        binding.deaths.single()()
        assertEquals(1, binding.unbinds, "without waiting for the link to notice")
    }

    @Test
    fun `the dead process is not bound again while the system still lists it`() {
        main = 100
        keep.onStart()
        binding.deaths.single()()
        keep.refresh()
        keep.onStop(); keep.onStart()
        assertEquals(1, binding.binds)
        main = null
        keep.refresh()
        assertEquals(1, binding.binds)
        main = 101
        keep.refresh()
        assertEquals(2, binding.binds, "the app runs again by itself")
    }

    @Test
    fun `a late word about an earlier process leaves the new binding alone`() {
        main = 100
        keep.onStart()
        main = 101
        keep.refresh()
        assertEquals(2, binding.binds)
        val unbinds = binding.unbinds
        binding.deaths.first()()
        assertEquals(unbinds, binding.unbinds)
        binding.deaths.last()()
        assertEquals(unbinds + 1, binding.unbinds)
    }
}
