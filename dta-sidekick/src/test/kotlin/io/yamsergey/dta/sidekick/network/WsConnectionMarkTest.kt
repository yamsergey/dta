package io.yamsergey.dta.sidekick.network

import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a script did to a connection's messages, or that it cut it, is on the connection too: its row and overview are marked. */
class WsConnectionMarkTest {

    @TempDir
    lateinit var dir: File

    private val store by lazy { NetworkStore(StorageDir(dir), pid = 7) }
    private val recorder by lazy { NetworkRecorder(store) { _, _ -> } }

    @AfterEach
    fun close() = store.close()

    private fun acted(description: String, cut: Boolean = false, dropped: Boolean = false) = listOf(
        InterventionRecord("s1", "Delay", rule = true, handlers = listOf(ScriptHandler.WS_RECEIVE), delayMs = 2000, dropped = dropped, closedConnection = cut, description = description),
    )

    @Test
    fun `the connection carries one record per script, without the messages' sums`() {
        val id = recorder.wsStarted("okhttp3-ws", "ws://h/ws", emptyList(), null)
        recorder.wsOpened(id)
        repeat(3) { n ->
            val m = recorder.wsMessage(id, Direction.IN, MessageOpcode.TEXT, "t$n".toByteArray(), null)!!
            recorder.recordIntervention(m, acted("messages delayed 2 s (rule)"))
        }
        val cut = recorder.wsMessage(id, Direction.IN, MessageOpcode.TEXT, "x".toByteArray(), null)!!
        recorder.recordIntervention(cut, acted("connection dropped (rule)", cut = true, dropped = true))

        val record = (store.get(id) as WsConnectionEntry).interventions.single()
        assertEquals("messages delayed 2 s (rule); connection dropped (rule)", record.description, "each thing said once")
        assertNull(record.delayMs, "not the messages' delays added up")
        assertTrue(record.closedConnection)
        assertEquals(false, record.dropped, "a dropped message is not a dropped connection")
        assertTrue(record.rule)
    }
}
