package io.yamsergey.dta.studio.network

import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.DaemonSession
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * D-298: the app was stopped (kill -STOP) and continued: its link was lost and came back to the SAME run (no restart). The tab
 * subscribes again once; asking the scope again for a restart that did not happen (D-054) is not a new subscription: the tab
 * watched and said so again within a moment, not false on each of five asks over ~9 s (a robot's health check read it false).
 */
class LinkBackWatchingTest {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)
    private val network = NetworkController(context, scope)

    @AfterTest
    fun tearDown() { scope.cancel(); daemon.close() }

    @Test
    fun `a link that comes back to the same run leaves the tab not watching once, not on every ask for a restart`() = runBlocking<Unit> {
        session.start()
        withTimeout(5_000) { network.state.first { it.watching } }
        withTimeout(5_000) { context.watching.first { it } }
        val seen = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val collector = scope.launch { network.state.collect { seen += it.watching } }
        daemon.ops.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "lost"))
        delay(300)
        daemon.ops.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "connected"))
        delay(7_500) // the asks for a restart: 5 x (1 s + the answer)
        collector.cancel()
        val s = network.state.value
        assertNull(s.error)
        assertTrue(s.watching, "the tab watches again")
        // the edges to not-watching in what the tab said: one resubscribe is the most the link's return needs
        val falses = seen.zipWithNext().count { (a, b) -> a && !b }
        assertEquals(true, falses <= 1, "not watching $falses times after the link came back (a resubscribe per ask): $seen")
    }
}
