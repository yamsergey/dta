package io.yamsergey.dta.sidecar.link

import kotlin.test.Test
import kotlin.test.assertEquals

/** The helper that binds the app's keep-alive service while a sidecar screen is visible (FR-002). */
class KeepAliveTest {
    private class FakeBinding : Binding {
        var binds = 0
        var unbinds = 0
        override fun bind(): Boolean { binds++; return true }
        override fun unbind() { unbinds++ }
    }

    private val processes = HashSet<String>()
    private val binding = FakeBinding()
    private val keep = KeepAlive("com.example.app", ProcessList { processes.toSet() }, binding)

    @Test
    fun `a visible screen binds when the main process is alive`() {
        processes += "com.example.app"
        keep.onStart()
        assertEquals(1, binding.binds)
    }

    @Test
    fun `a closed app is never started by binding`() {
        processes += "com.example.app:dta"
        keep.onStart()
        assertEquals(0, binding.binds)
    }

    @Test
    fun `the screen stopping unbinds`() {
        processes += "com.example.app"
        keep.onStart()
        keep.onStop()
        assertEquals(1, binding.unbinds)
    }

    @Test
    fun `no double bind and no unbind without a bind`() {
        processes += "com.example.app"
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
        processes += "com.example.app"
        keep.refresh()
        assertEquals(1, binding.binds)
    }

    @Test
    fun `refresh when no screen is visible binds nothing`() {
        processes += "com.example.app"
        keep.refresh()
        assertEquals(0, binding.binds)
    }

    @Test
    fun `a screen shown again after stopping binds again`() {
        processes += "com.example.app"
        keep.onStart(); keep.onStop(); keep.onStart()
        assertEquals(2, binding.binds)
    }

    @Test
    fun `an app that died while bound is unbound on refresh and bound again when it returns`() {
        processes += "com.example.app"
        keep.onStart()
        processes.clear()
        keep.refresh()
        assertEquals(1, binding.unbinds)
        processes += "com.example.app"
        keep.refresh()
        assertEquals(2, binding.binds)
    }
}
