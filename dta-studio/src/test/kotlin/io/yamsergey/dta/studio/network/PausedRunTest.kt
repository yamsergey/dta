package io.yamsergey.dta.studio.network

import io.yamsergey.dta.protocol.network.EntryChange
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkEntryEvent
import io.yamsergey.dta.protocol.ops.AppConnectionEvent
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 079 US6: an app Android paused and the person opened again is the same run; the Network list neither restarts nor loses rows. */
class PausedRunTest {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)
    private val network = NetworkController(context, scope)

    @AfterTest
    fun tearDown() { scope.cancel(); daemon.close() }

    private suspend fun await(check: (NetworkViewState) -> Boolean): NetworkViewState {
        val s = withTimeout(5_000) { network.state.first(check) }
        assertNull(s.error, "error after the step")
        assertTrue(s.watching, "the live list watches after the step")
        return s
    }

    /**
     * D-325: the daemon's live feed of the app's old link does not follow the app across a pause. After the thaw the tab asks the daemon
     * again (the same run: the rows stay, no restart banner) and shows what it lists now, also when no live event came.
     */
    @Test
    fun `after the thaw the list follows the daemon even when no live event came`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 }
        withTimeout(5_000) { context.watching.first { it } }
        daemon.ops.appEventFlow.emit(AppConnectionEvent("emulator-5554", "com.example.shop", "paused"))
        delay(300)
        // While paused or just after the thaw the app took two more requests; the feed told the tab nothing.
        daemon.ops.listed = { daemon.ops.entries + http(4) + http(5) }
        daemon.ops.listScope = daemon.ops.listScope!!.copy(entries = 5, run = daemon.ops.listScope!!.run!!.copy(entries = 5))
        daemon.ops.appEventFlow.emit(AppConnectionEvent("emulator-5554", "com.example.shop", "resumed"))
        val followed = await { it.list.rows.size == 5 }
        assertNull(followed.restart, "the same run: no restart banner")
        assertEquals(5L, followed.scope!!.run!!.entries)
    }

    private fun http(n: Int) = HttpEntry("r1-1:$n", "r1-1", 1_700_000_000_000 + n * 1000L, "okhttp3", method = "GET", url = "https://api.example.com/v1/n/$n", state = HttpState.COMPLETE, status = 200)

    @Test
    fun `entries before and after a pause stay, the feed goes on, nothing starts over`() = runBlocking<Unit> {
        session.start()
        val before = await { it.list.rows.size == 3 }
        withTimeout(5_000) { context.watching.first { it } }
        val asked = daemon.ops.queries.size
        for (state in listOf("paused", "resumed")) {
            daemon.ops.appEventFlow.emit(AppConnectionEvent("emulator-5554", "com.example.shop", state))
            delay(100)
        }
        // The restart rule asks again at once when an app starts; waiting out its first ask.
        delay(1_500)
        val after = await { it.list.rows.size == 3 }
        assertEquals(before.list.rows.map { it.id }, after.list.rows.map { it.id }, "the rows before the pause stay")
        assertNull(after.restart, "no 'the app restarted' banner")
        assertTrue(daemon.ops.queries.size > asked, "the list is asked again after the thaw (D-325: the daemon's feed of the paused link is gone), without starting over")
        // The feed resumes from where it was: a new entry arrives live.
        daemon.ops.events.emit(NetworkEntryEvent(http(4), EntryChange.CREATED))
        val grown = await { it.list.rows.size == 4 }
        assertEquals("r1-1:4", grown.list.rows.first { it.id == "r1-1:4" }.id)
        // As a control, a real restart (ended, connected) does ask again.
        daemon.ops.appEventFlow.emit(AppConnectionEvent("emulator-5554", "com.example.shop", "ended"))
        daemon.ops.appEventFlow.emit(AppConnectionEvent("emulator-5554", "com.example.shop", "connected"))
        withTimeout(5_000) { while (daemon.ops.queries.size == asked) delay(20) }
    }

    /**
     * D-326: the restart banner belongs to the app whose run restarted. After a link came back (lost then connected, or a thaw) the tab keeps
     * "the run before" for a few asks; choosing another app must not carry it over and name the other app's run as the restart.
     */
    @Test
    fun `an app switch does not carry the first app's restart banner to the second`() = runBlocking<Unit> {
        daemon.ops.appInfos = listOf(io.yamsergey.dta.protocol.ops.AppInfo("com.example.shop", true), io.yamsergey.dta.protocol.ops.AppInfo("com.example.plain", false))
        session.start()
        await { it.list.rows.size == 3 }
        withTimeout(5_000) { context.watching.first { it } }
        for (state in listOf("lost", "connected")) daemon.ops.appEventFlow.emit(AppConnectionEvent("emulator-5554", "com.example.shop", state))
        delay(300)
        // The second app's own run, not the one before the first app's link came back.
        daemon.ops.listScope = io.yamsergey.dta.protocol.network.HistoryScope(false, 3, io.yamsergey.dta.protocol.network.ScopeRun("r9-9", 3, startedMs = 1_700_000_900_000))
        context.chooseApp("com.example.plain")
        val switched = await { it.app == "com.example.plain" && it.scope?.run?.runId == "r9-9" }
        assertNull(switched.restart, "no restart banner of the other app: ${switched.restart}")
    }
}
