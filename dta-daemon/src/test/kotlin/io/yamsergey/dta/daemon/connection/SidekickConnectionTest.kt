package io.yamsergey.dta.daemon.connection

import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.IdentityReport
import io.yamsergey.dta.protocol.rpc.MethodRegistry
import io.yamsergey.dta.protocol.rpc.PROTOCOL_VERSION
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SidekickConnectionTest {

    private fun registryWithDiagnostics() = MethodRegistry().apply {
        register("echo") { ctx -> ctx.params ?: JsonPrimitive("empty") }
        register("identity") {
            DtaJson.encodeToJsonElement(
                IdentityReport.serializer(),
                IdentityReport(
                    protocolVersion = PROTOCOL_VERSION,
                    sidekickVersion = "0.1.0",
                    packageName = "com.example.fixture",
                    capabilities = listOf(
                        io.yamsergey.dta.protocol.rpc.CapabilityStatus(
                            "channel",
                            io.yamsergey.dta.protocol.rpc.CapabilityStatus.Status.AVAILABLE,
                        ),
                    ),
                ),
            )
        }
        register("hang") { Thread.sleep(1_000); JsonPrimitive("late") }
    }

    /**
     * D-050: a caller cancelled while the dial waits (a subscription that went away, the app's process
     * ending) is a cancellation, not "cannot reach sidekick": wrapped, the connection manager cached it for
     * its cooldown and the next query answered "cannot reach sidekick (StandaloneCoroutine was cancelled)".
     */
    @Test
    fun `a dial whose caller is cancelled ends as a cancellation, not as cannot reach`() = runBlocking {
        // Takes the TCP connection and never answers the WebSocket handshake: the dial waits.
        java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress()).use { silent ->
            val accepted = Thread { runCatching { while (true) silent.accept() } }.apply { isDaemon = true; start() }
            val e = assertFailsWith<Exception> {
                kotlinx.coroutines.withTimeout(300.milliseconds) {
                    SidekickConnection.connect(uri = URI("ws://127.0.0.1:${silent.localPort}/"), expectedPackage = "com.example.fixture")
                }
            }
            assertTrue(e is kotlinx.coroutines.TimeoutCancellationException, "a cancellation, not wrapped: $e")
            accepted.interrupt()
        }
    }

    @Test
    fun `connects, completes hello, and fetches identity`() = runBlocking {
        TestWsServer(registryWithDiagnostics()).use { server ->
            val connection = SidekickConnection.connect(
                uri = URI("ws://127.0.0.1:${server.port}/"),
                expectedPackage = "com.example.fixture",
            )
            assertEquals("com.example.fixture", connection.hello.packageName)
            assertEquals(PROTOCOL_VERSION, connection.hello.protocolVersion)

            val identity = DtaJson.decodeFromJsonElement(
                IdentityReport.serializer(),
                connection.request("identity"),
            )
            assertEquals("com.example.fixture", identity.packageName)
            assertEquals("channel", identity.capabilities.single().name)
            connection.close()
        }
    }

    @Test
    fun `100 concurrent requests each get their own response`() = runBlocking {
        TestWsServer(registryWithDiagnostics()).use { server ->
            val connection = SidekickConnection.connect(URI("ws://127.0.0.1:${server.port}/"))
            val results = (1..100).map { n ->
                async {
                    n to connection.request("echo", buildJsonObject { put("n", n) })
                }
            }.awaitAll()

            results.forEach { (n, result) ->
                assertEquals(n, result.jsonObject["n"]!!.jsonPrimitive.int, "response cross-matched for $n")
            }
            connection.close()
        }
    }

    @Test
    fun `large requests from many threads at once are all sent - one send at a time`() = runBlocking {
        TestWsServer(registryWithDiagnostics()).use { server ->
            val connection = SidekickConnection.connect(URI("ws://127.0.0.1:${server.port}/"))
            // Big frames keep each send pending long enough for the next one to overlap it.
            val big = "x".repeat(2 shl 20)
            val results = (1..16).map { n ->
                async(kotlinx.coroutines.Dispatchers.IO) { n to connection.request("echo", buildJsonObject { put("n", n); put("pad", big) }, 30.seconds) }
            }.awaitAll()
            results.forEach { (n, result) -> assertEquals(n, result.jsonObject["n"]!!.jsonPrimitive.int) }
            connection.close()
        }
    }

    /** Plain-HTTP stand-in for a pre-rewrite 0.9.x sidekick: same socket, never upgrades to WebSocket. */
    private fun httpServer(status: Int, body: String): com.sun.net.httpserver.HttpServer {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return server
    }

    @Test
    fun `an old 0_9 sidekick answering plain HTTP is named with both versions and the remedy`() = runBlocking {
        val server = httpServer(200, """{"name":"ADT Sidekick","version":"0.9.39-LOCAL.16","endpoints":["/health"]}""")
        try {
            val e = assertFailsWith<VersionIncompatibleException> {
                SidekickConnection.connect(URI("ws://127.0.0.1:${server.address.port}/"), clientVersion = "0.10.0-SNAPSHOT.137 (build 2026-11-29T13:06:06Z)")
            }
            val m = e.message!!
            assertTrue("0.9.39-LOCAL.16" in m, m)
            assertTrue("0.10.0-SNAPSHOT.137" in m, m)
            assertTrue("remove the explicit dta-sidekick dependency" in m, m)
            assertTrue("then rebuild" in m, m)
            assertTrue("build 2026" !in m, "the remedy names a version a dependency can say: $m")
            assertTrue("restart the app" !in m, m)
        } finally {
            server.stop(0)
        }
    }

    /**
     * D-404: a stalled app does not answer the upgrade; by the time it is asked again it may run, and its sidekick answers
     * anything but an upgrade with 400.
     */
    @Test
    fun `an app that does not answer in time is said not to have answered, not to speak plain HTTP`() = runBlocking {
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val taken = java.util.concurrent.atomic.AtomicInteger()
        val held = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
        Thread {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                held += socket
                if (taken.getAndIncrement() == 0) continue // the upgrade: never answered
                socket.getInputStream().read(ByteArray(1024))
                socket.getOutputStream().apply { write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray()); flush() }
                socket.close()
            }
        }.apply { isDaemon = true; start() }
        try {
            val e = assertFailsWith<ConnectException> {
                SidekickConnection.connect(URI("ws://127.0.0.1:${server.localPort}/"), requestTimeout = 500.milliseconds)
            }
            val m = e.message!!
            assertTrue("the app did not answer" in m, m)
            assertTrue((e as Any) is io.yamsergey.dta.daemon.connection.StalledAppException, "a stall is told apart: $e")
            assertTrue("plain HTTP" !in m && "rebuild" !in m, m)
            val said = io.yamsergey.dta.daemon.server.OperationDispatcher.unreachable("io.example", e)
            assertTrue("built with DTA" !in said && said.startsWith("Cannot reach DTA inside io.example: the app did not answer"), said)
            // With nothing to say more, it stays the right question.
            val other = io.yamsergey.dta.daemon.server.OperationDispatcher.unreachable("io.example", ConnectException("cannot reach sidekick"))
            assertTrue(other.endsWith("Is the app running and built with DTA?"), other)
        } finally {
            server.close()
            held.forEach { it.close() }
        }
    }

    @Test
    fun `an unknown plain HTTP answer says the socket is not a DTA sidekick, not restart`() = runBlocking {
        val server = httpServer(404, "nope")
        try {
            val e = assertFailsWith<ConnectException> {
                SidekickConnection.connect(URI("ws://127.0.0.1:${server.address.port}/"))
            }
            val m = e.message!!
            assertTrue(e !is VersionIncompatibleException, m)
            assertTrue("answers plain HTTP" in m, m)
            assertTrue("restart the app" !in m, m)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `incompatible server version fails at connect naming both versions with remedy`() = runBlocking {
        TestWsServer(registryWithDiagnostics(), protocolVersion = 99).use { server ->
            val e = assertFailsWith<VersionIncompatibleException> {
                SidekickConnection.connect(URI("ws://127.0.0.1:${server.port}/"))
            }
            assertTrue("$PROTOCOL_VERSION" in e.message!!, e.message)
            assertTrue("99" in e.message!!, e.message)
            assertTrue("rebuild" in e.message!!.lowercase(), "remedy expected: ${e.message}")
        }
    }

    @Test
    fun `wrong package in hello result is a wrong-socket connect failure`() = runBlocking {
        TestWsServer(registryWithDiagnostics(), packageName = "com.somebody.else").use { server ->
            val e = assertFailsWith<ConnectException> {
                SidekickConnection.connect(
                    URI("ws://127.0.0.1:${server.port}/"),
                    expectedPackage = "com.example.fixture",
                )
            }
            assertTrue("com.somebody.else" in e.message!!)
        }
    }

    @Test
    fun `slow request times out with an actionable error and the connection stays usable`() = runBlocking {
        TestWsServer(registryWithDiagnostics()).use { server ->
            val connection = SidekickConnection.connect(URI("ws://127.0.0.1:${server.port}/"))

            assertFailsWith<RequestTimeoutException> {
                connection.request("hang", timeout = 200.milliseconds)
            }
            // The late response for "hang" must be ignored, not crash anything,
            // and subsequent requests keep working.
            val result = connection.request("echo", buildJsonObject { put("ok", 1) }, timeout = 5.seconds)
            assertEquals(1, result.jsonObject["ok"]!!.jsonPrimitive.int)
            connection.close()
        }
    }

    @Test
    fun `sidekick error responses surface code and message`() = runBlocking {
        TestWsServer(registryWithDiagnostics()).use { server ->
            val connection = SidekickConnection.connect(URI("ws://127.0.0.1:${server.port}/"))
            val e = assertFailsWith<SidekickRpcException> {
                connection.request("no_such_method")
            }
            assertTrue("no_such_method" in e.message!!)
            connection.close()
        }
    }
}
