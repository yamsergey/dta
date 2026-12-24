package io.yamsergey.dta.studio.timeline

import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.timeline.Kinds
import io.yamsergey.dta.protocol.timeline.Sources
import io.yamsergey.dta.protocol.timeline.TimelineRead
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Feature 080: while the Timeline switch is off nothing is requested from the daemon for it; turning it on starts reading. */
class TimelineSwitchOffControllerTest {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)
    private val timeline = TimelineController(context, scope, enabled = false)

    @AfterTest
    fun tearDown() {
        scope.cancel()
        daemon.close()
    }

    @Test
    fun `off reads nothing, on reads the kept events`() = runBlocking<Unit> {
        val click = TimelineControllerSupport.click(1)
        daemon.ops.timeline.ingest(TimelineRead(1, listOf(click), lastSeq = 1))
        session.start()
        timeline.setActive(true)
        // the app is known to the tab, and still nothing is subscribed or paged
        withTimeout(5_000) { timeline.state.first { it.app != null } }
        delay(700)
        val off = timeline.state.value
        assertFalse(off.watching, "off: no subscription")
        assertFalse(off.loading, "off: nothing loading")
        assertTrue(off.view.events.isEmpty(), "off: no events read")
        assertEquals(null, off.error)

        timeline.setEnabled(true)
        val on = withTimeout(5_000) { timeline.state.first { it.view.events.size == 1 && it.watching } }
        assertNotNull(on.app)
        assertEquals(Sources.INPUT, on.view.events.single().source)
        assertEquals(Kinds.CLICK, on.view.events.single().kind)
    }

    @Test
    fun `turning it off again stops watching`() = runBlocking<Unit> {
        daemon.ops.timeline.ingest(TimelineRead(1, listOf(TimelineControllerSupport.click(1)), lastSeq = 1))
        session.start()
        timeline.setActive(true)
        timeline.setEnabled(true)
        withTimeout(5_000) { timeline.state.first { it.watching } }
        timeline.setEnabled(false)
        withTimeout(5_000) { timeline.state.first { !it.watching && it.view.events.isEmpty() } }
    }
}

internal object TimelineControllerSupport {
    fun click(seq: Long) = io.yamsergey.dta.protocol.timeline.TimelineEvent(
        "1:$seq", seq, 1_000 + seq, 1_000 + seq, Sources.INPUT, Kinds.CLICK,
        input = io.yamsergey.dta.protocol.timeline.InputPayload(io.yamsergey.dta.protocol.timeline.InputAction.CLICK, text = "Delete", via = "view"),
    )
}
