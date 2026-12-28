package io.yamsergey.dta.daemon.connection

import io.yamsergey.dta.daemon.discovery.ConnectionKey
import io.yamsergey.dta.protocol.rpc.MethodRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A request in flight on a link DTA cuts says why it was cut: not "closed by this side", which says nothing of the app. */
class ConnectionCutTest {
    private val key = ConnectionKey("emulator-5554", "com.example.fixture")

    /** What the request in flight ended with when [cut] took its connection; the app's ping is never answered after the first. */
    private fun cutUnder(frozen: Boolean = false, cut: suspend (SidekickConnectionManager) -> Unit): Throwable {
        val registry = MethodRegistry().apply { register("hang") { Thread.sleep(3_000); JsonPrimitive("late") } }
        var failed: Throwable? = null
        TestWsServer(registry).use { server ->
            val manager = SidekickConnectionManager(
                forwardOps = ForwardOps(forward = { server.port }, remove = { _, _ -> }),
                connector = { _, port -> SidekickConnection.connect(URI("ws://127.0.0.1:$port/")) },
                probe = { false },
                log = {},
                frozen = { frozen },
            )
            runBlocking {
                supervisorScope {
                    val connection = manager.connect(key)
                    val inFlight = async { connection.request("hang", timeout = 60.seconds) }
                    delay(200)
                    cut(manager)
                    failed = runCatching { inFlight.await() }.exceptionOrNull()
                }
            }
        }
        return failed!!
    }

    @Test
    fun `a read cut because the app stopped answering says the app did not answer`() {
        val e = cutUnder { it.held(key) }
        assertTrue(e is RequestTimeoutException && "may be stalled" in e.message!!, "$e")
    }

    @Test
    fun `a read cut by the next call's check says the same`() {
        val e = cutUnder { runCatching { it.connect(key) } }
        assertTrue(e is RequestTimeoutException && "may be stalled" in e.message!!, "$e")
    }

    @Test
    fun `a read cut because Android froze the app says so`() {
        val e = cutUnder { it.paused(key) }
        assertTrue("may be stalled" in e.message!! || "paused" in e.message!!, "$e")
    }

    @Test
    fun `a read cut because the app's process ended says that`() {
        val e = cutUnder { it.ended(key) }
        assertTrue("process ended" in e.message!!, "$e")
    }

    @Test
    fun `a read cut because DTA closed the link says who closed what`() {
        val e = cutUnder { it.close(key) }
        assertTrue("DTA closed its connection to the app" in e.message!!, "$e")
    }
}
