package io.yamsergey.dta.protocol.rpc

import io.yamsergey.dta.protocol.wire.HandshakeFailedException
import io.yamsergey.dta.protocol.wire.WebSocketConnection
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** [RpcClient] against a real [ServerSession] over loopback TCP (feature 081, contracts/wire-client.md). */
class RpcClientTest {

    private class Server(protocolVersion: Int = PROTOCOL_VERSION) : AutoCloseable {
        val registry = MethodRegistry().apply {
            register("echo") { it.params ?: JsonPrimitive("empty") }
            register("slow") { Thread.sleep(600); JsonPrimitive("late") }
            register("boom") { throw InvalidParamsException("bad things") }
            register("blobs") { ctx ->
                ctx.attachBinary(byteArrayOf(1, 2, 3))
                ctx.attachBinary(ByteArray(70_000) { it.toByte() })
                ctx.markDegraded("layout", "no pixels")
                JsonPrimitive("two")
            }
            register("push") { ctx -> ctx.sendEvent("network.tick", buildJsonObject { put("n", 1) }); ctx.sendEvent("network.tick", buildJsonObject { put("n", 2) }); JsonPrimitive("sent") }
        }
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port get() = server.localPort
        val sessions = CopyOnWriteArrayList<ServerSession>()
        val sockets = CopyOnWriteArrayList<Socket>()
        private val identity = SessionIdentity("com.example.fixture", "9.9.9", protocolVersion)

        init {
            Thread({
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: Exception) { break }
                    sockets += socket
                    Thread({
                        WebSocketConnection(
                            socket.getInputStream(), socket.getOutputStream(),
                            ServerSessionConnectionListener(identity, registry) { sessions += it },
                        ).run()
                    }, "test-server").apply { isDaemon = true; start() }
                }
            }, "test-accept").apply { isDaemon = true; start() }
        }

        override fun close() { server.close(); sockets.forEach { runCatching { it.close() } } }
    }

    private fun connect(
        server: Server,
        timeoutMs: Long = 5_000,
        helloTimeoutMs: Long = 5_000,
        onEvent: (Event) -> Unit = {},
        onLost: (String) -> Unit = {},
    ): RpcClient {
        val socket = Socket(InetAddress.getLoopbackAddress(), server.port)
        return RpcClient.start(socket.getInputStream(), socket.getOutputStream(), "dta-test", "1.2.3", timeoutMs, helloTimeoutMs, onEvent, onLost)
    }

    @Test
    fun `hello completes and answers the server identity`() = Server().use { server ->
        connect(server).use { client ->
            assertEquals("com.example.fixture", client.hello.packageName)
            assertEquals("9.9.9", client.hello.serverVersion)
            assertEquals(PROTOCOL_VERSION, client.hello.protocolVersion)
            assertTrue(client.isOpen)
        }
    }

    @Test
    fun `a protocol mismatch is refused with the version error`() = Server(protocolVersion = PROTOCOL_VERSION + 1).use { server ->
        val e = assertFailsWith<RpcErrorException> { connect(server) }
        assertEquals(ErrorCodes.VERSION_INCOMPATIBLE, e.code)
        assertNotNull(e.details)
    }

    @Test
    fun `a server that never upgrades fails the start with its status line`() {
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { plain ->
            Thread {
                val s = plain.accept()
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(s.getInputStream().read().toChar())
                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
                s.getOutputStream().flush()
            }.apply { isDaemon = true; start() }
            val socket = Socket(InetAddress.getLoopbackAddress(), plain.localPort)
            val e = assertFailsWith<HandshakeFailedException> {
                RpcClient.start(socket.getInputStream(), socket.getOutputStream(), "dta-test", "1")
            }
            assertEquals("HTTP/1.1 200 OK", e.statusLine)
        }
    }

    @Test
    fun `concurrent calls each get their own answer with their own id`() = Server().use { server ->
        connect(server).use { client ->
            val futures = (1..100).map { n -> n to client.callAsync("echo", buildJsonObject { put("n", n) }) }
            futures.forEach { (n, f) -> assertEquals(n, f.get(5, TimeUnit.SECONDS).result.jsonObject["n"]!!.jsonPrimitive.int) }
        }
    }

    @Test
    fun `a server error arrives as RpcErrorException with its code`() = Server().use { server ->
        connect(server).use { client ->
            val e = assertFailsWith<RpcErrorException> { client.call("boom") }
            assertEquals(ErrorCodes.INVALID_PARAMS, e.code)
            val unknown = assertFailsWith<RpcErrorException> { client.call("nope") }
            assertEquals(ErrorCodes.METHOD_NOT_FOUND, unknown.code)
        }
    }

    @Test
    fun `a call has its own timeout, the late answer is ignored and the link stays usable`() = Server().use { server ->
        connect(server).use { client ->
            val e = assertFailsWith<RpcTimeoutException> { client.call("slow", timeoutMs = 100) }
            assertTrue("slow" in e.message!!)
            assertTrue(client.isOpen)
            Thread.sleep(700) // the late response arrives for an id nobody waits for
            assertEquals("empty", client.call("echo").result.jsonPrimitive.content)
            // a per-call longer timeout waits it out
            assertEquals("late", client.call("slow", timeoutMs = 5_000).result.jsonPrimitive.content)
        }
    }

    @Test
    fun `events reach the listener in order`() = Server().use { server ->
        val events = CopyOnWriteArrayList<Event>()
        val two = CountDownLatch(2)
        connect(server, onEvent = { events += it; two.countDown() }).use { client ->
            client.call("push")
            assertTrue(two.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("network.tick", "network.tick"), events.map { it.name })
            assertEquals(listOf(1, 2), events.map { it.data!!.jsonObject["n"]!!.jsonPrimitive.int })
            assertTrue(events[0].seq < events[1].seq)
        }
    }

    @Test
    fun `binary attachments are reassembled per request id, with degradation markers`() = Server().use { server ->
        connect(server).use { client ->
            val futures = (1..10).map { client.callAsync("blobs") }
            futures.forEach { f ->
                val reply = f.get(5, TimeUnit.SECONDS)
                assertEquals(2, reply.binaries.size)
                assertContentEquals(byteArrayOf(1, 2, 3), reply.binaries[0])
                assertContentEquals(ByteArray(70_000) { it.toByte() }, reply.binaries[1])
                assertEquals("layout", reply.degraded!!.single().capability)
            }
            // a plain call stays without attachments
            assertTrue(client.call("echo").binaries.isEmpty())
        }
    }

    @Test
    fun `losing the link fails what is in flight, tells the listener once, and refuses new calls`() = Server().use { server ->
        val lost = CopyOnWriteArrayList<String>()
        val gone = CountDownLatch(1)
        connect(server, onLost = { lost += it; gone.countDown() }).use { client ->
            val inFlight = client.callAsync("slow", timeoutMs = 5_000)
            Thread.sleep(100)
            server.sockets.forEach { it.close() }
            assertTrue(gone.await(5, TimeUnit.SECONDS))
            val e = assertFailsWith<java.util.concurrent.ExecutionException> { inFlight.get(5, TimeUnit.SECONDS) }
            assertTrue(e.cause is RpcConnectionLostException)
            assertFalse(client.isOpen)
            assertFailsWith<RpcConnectionLostException> { client.call("echo") }
            assertEquals(1, lost.size)
            assertTrue(lost.single().startsWith("app disconnected"), lost.single())
        }
    }

    @Test
    fun `closing from this side ends the link without telling the loss listener`() = Server().use { server ->
        val lost = CopyOnWriteArrayList<String>()
        val client = connect(server, onLost = { lost += it })
        client.close()
        assertFalse(client.isOpen)
        assertFailsWith<RpcConnectionLostException> { client.call("echo") }
        Thread.sleep(200)
        assertTrue(lost.isEmpty())
    }
}
