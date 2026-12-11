package io.yamsergey.dta.studio

import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * D-183: a subscription cancelled while its subscribe request is still in flight was never unsubscribed:
 * the daemon went on watching for a client that had stopped listening (LayoutControllerTest, "a hidden view watches nothing").
 */
class DaemonClientSubscriptionCancelTest {
    private val daemon = TestDaemon()

    @AfterTest
    fun tearDown() = daemon.close()

    @Test
    fun `a subscription cancelled at any moment of subscribing leaves no watcher on the daemon`() = runBlocking<Unit> {
        val client = daemon.connect(ClientKind.IDE).client
        val params = JsonObject(mapOf("device" to JsonPrimitive("emulator-5554"), "app" to JsonPrimitive("com.example.shop")))
        // Cancelled after 0, 50, 100 ... microseconds: some land before the request, some while it is answered, some after.
        repeat(300) { i ->
            val job = launch(Dispatchers.IO) { client.layoutChanges(params).collect { } }
            val until = System.nanoTime() + (i % 40) * 50_000L
            while (System.nanoTime() < until) Thread.yield()
            job.cancel()
            job.join()
        }
        withTimeout(10_000) { while (daemon.ops.signalWatchers.get() != 0) delay(20) }
        assertEquals(0, daemon.ops.signalWatchers.get())
    }
}
