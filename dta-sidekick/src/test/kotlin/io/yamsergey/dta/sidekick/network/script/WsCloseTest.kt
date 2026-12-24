package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptLogLevel
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.sidekick.network.NetworkRecorder
import io.yamsergey.dta.sidekick.network.WsScripting
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Spec 081 T006: `conn.close()` cuts a WebSocket connection the way a network failure does, and the history says so. */
class WsCloseTest {

    @TempDir
    lateinit var dir: File

    private val store by lazy { NetworkStore(StorageDir(dir), pid = 7) }
    private val recorder by lazy { NetworkRecorder(store) { _, _ -> } }
    private val scripts = ScriptRuntime()
    private val cut = mutableListOf<String>()
    private var refuse: String? = null

    init {
        scripts.host = object : ScriptHost {
            override fun close(connectionId: String) { refuse?.let { throw IllegalStateException(it) }; cut += connectionId }
            override fun push(connectionId: String, text: String?, bytes: ByteArray?, scriptId: String, handler: ScriptHandler?, delayMs: Long, onFailure: (String) -> Unit) = Unit
            override fun connections() = listOf(ScriptConnection("ws://h/a", "okhttp3-ws", "other"))
        }
    }

    @AfterEach
    fun close() = store.close()

    private fun connection(): String = recorder.wsStarted("okhttp3-ws", "ws://h/ws", emptyList(), null).also { recorder.wsOpened(it) }

    @Test
    fun `conn close in a message handler cuts that connection after the message is recorded, with the script's own words`() {
        val rule = scripts.install(
            """function onWsReceive(msg, conn){ description("connection dropped (rule)"); conn.close(); return drop(); }""",
            name = "Drop connection · ws://h/ws", origin = ScriptOrigin.RULE,
        ).id
        val id = connection()
        val decision = WsScripting(recorder, scripts).handle(id, Direction.IN, MessageOpcode.TEXT, "tick", null, null)
        assertEquals(true, decision.dropped, "the message that met the cut is not delivered")
        assertEquals(listOf(id), cut)
        val message = store.list(limit = 100).entries.filterIsInstance<WsMessageEntry>().single()
        val record = message.interventions.single()
        assertEquals(rule, record.scriptId)
        assertEquals(true, record.closedConnection)
        assertEquals(true, record.dropped)
        assertEquals(true, record.rule)
        assertEquals("connection dropped (rule)", record.description)
        assertEquals(1, scripts.info(rule)!!.changes, "a cut counts as a change")
    }

    @Test
    fun `a handler that does not call close cuts nothing`() {
        scripts.install("""function onWsReceive(msg, conn){ return drop(); }""")
        WsScripting(recorder, scripts).handle(connection(), Direction.IN, MessageOpcode.TEXT, "tick", null, null)
        assertEquals(emptyList(), cut)
    }

    @Test
    fun `a cut that cannot happen is logged with the script and the entry, the traffic is not broken`() {
        refuse = "this WebSocket library offers DTA no way to cut connection x"
        val id = scripts.install("""function onWsReceive(msg, conn){ conn.close(); }""").id
        val conn = connection()
        WsScripting(recorder, scripts).handle(conn, Direction.IN, MessageOpcode.TEXT, "tick", null, null)
        val line = scripts.logs(0).lines.single { it.level == ScriptLogLevel.ERROR }
        assertEquals(id, line.scriptId)
        assertTrue("no way to cut" in line.message, line.message)
    }

    @Test
    fun `close from a timer, on a connection from connections(), cuts at once`() {
        val scheduler = io.yamsergey.dta.sidekick.util.ManualScheduler()
        val timed = ScriptRuntime(timers = scheduler)
        timed.host = scripts.host
        timed.install("""after(100, function () { connections().forEach(function (c) { c.close(); }); });""")
        scheduler.advance(100)
        assertEquals(listOf("other"), cut)
    }

    @Test
    fun `close in a message handler is the adapter's to do, even without a host`() {
        val bare = ScriptRuntime()
        bare.install("""function onWsReceive(msg, conn){ conn.close(); }""")
        val result = bare.current()!!.onWsReceive(ScriptMessage.text("x"), ScriptConnection("ws://h", "okhttp3-ws", "c1"))
        assertEquals(listOf("c1"), result.closes, "in a message handler the cut is the adapter's to do")
        assertNull(result.error)
    }
}
