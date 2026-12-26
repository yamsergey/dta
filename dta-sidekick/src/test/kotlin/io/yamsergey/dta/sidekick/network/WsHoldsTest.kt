package io.yamsergey.dta.sidekick.network

import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.sidekick.network.script.ScriptRuntime
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A held message (`hold()`, the Delay messages rule) reaches the app its hold after its own arrival, in order (FR-030a). */
class WsHoldsTest {

    @TempDir
    lateinit var dir: File

    private val store by lazy { NetworkStore(StorageDir(dir), pid = 7) }
    private val recorder by lazy { NetworkRecorder(store) { _, _ -> } }
    private val scripts = ScriptRuntime()
    private val got = CopyOnWriteArrayList<Pair<String, Long>>()
    private val delivery = object : WsDelivery {
        override fun alive() = true
        override fun ping() = false
        override fun deliver(message: PushMessage) {
            assertTrue(WsPushGuard.delivering, "not recorded or scripted a second time")
            got += message.text!! to System.nanoTime()
        }
    }
    private val holds = WsHolds { delivery }
    private val scripting by lazy { WsScripting(recorder, scripts, holds) }
    private val id by lazy { recorder.wsStarted("okhttp3-ws", "ws://h/ws", emptyList(), null).also(recorder::wsOpened) }

    @AfterEach
    fun close() = store.close()

    private fun receive(text: String) = scripting.handle(id, Direction.IN, MessageOpcode.TEXT, text, null, null)

    @Test
    fun `messages that arrive together are each delivered after the hold, not one hold after another`() {
        scripts.install("""function onWsReceive(msg, conn) { if (msg.text != "free") hold(300); }""")
        val start = System.nanoTime()
        val held = (1..5).map { receive("m$it") }
        val free = receive("free")
        assertTrue((System.nanoTime() - start) / 1_000_000 < 250, "the reading thread is not held")
        assertTrue(held.all { it.dropped }, "DTA delivers them itself")
        assertTrue(free.dropped, "a message after held ones waits its turn")
        assertTrue(got.isEmpty())
        holds.drain(id)
        assertEquals(listOf("m1", "m2", "m3", "m4", "m5", "free"), got.map { it.first })
        val last = (got.last().second - start) / 1_000_000
        assertTrue(got.first().second - start >= 300_000_000 && last < 900, "after $last ms")
        // Nothing waiting: a message the script leaves alone goes on as it came.
        assertFalse(receive("free").dropped)
    }

    @Test
    fun `what is still held when the connection breaks is not delivered`() {
        scripts.install("""function onWsReceive(msg, conn) { hold(300); }""")
        receive("a")
        holds.discard(id)
        Thread.sleep(400)
        assertTrue(got.isEmpty())
    }
}
