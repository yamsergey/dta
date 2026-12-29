package io.yamsergey.dta.sidecar.link

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The notification goes with the app's process (feature 081, bridge contract): the app cannot remove it when it is killed. */
class StaleNotificationTest {
    private var main: Int? = 100
    private var cancels = 0
    private val stale = StaleNotification({ main }) { cancels++ }

    @Test
    fun `an app that runs keeps its notification, one that does not loses it`() {
        stale.appGone()
        assertEquals(0, cancels)
        main = null
        stale.appGone()
        assertEquals(1, cancels)
    }

    @Test
    fun `a process that died and is still listed counts as gone, a new one does not`() {
        stale.appGone(dead = 100)
        assertEquals(1, cancels)
        main = 101
        stale.appGone(dead = 100)
        assertEquals(1, cancels)
    }

    @Test
    fun `the death the keep-alive hears is told, and the sidecar sweeps at its start and when the link finds no app`() {
        val died = ArrayList<Int>()
        val deaths = ArrayList<() -> Unit>()
        val keep = KeepAlive(object : Binding {
            override fun bind(onDead: () -> Unit): Boolean { deaths += onDead; return true }
            override fun unbind() {}
        }, onDied = { died += it }) { main }
        keep.onStart()
        keep.answered()
        deaths.single()()
        assertEquals(listOf(100), died)
        val session = File("src/main/kotlin/io/yamsergey/dta/sidecar/SidecarSession.kt").readText()
        assertTrue("stale.appGone()" in session && "LinkState.NOT_RUNNING) stale.appGone()" in session)
        assertTrue("session.stale.appGone(" in File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText())
    }
}
