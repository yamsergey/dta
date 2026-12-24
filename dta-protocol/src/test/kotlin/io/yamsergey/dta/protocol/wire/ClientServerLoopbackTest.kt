package io.yamsergey.dta.protocol.wire

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The client half against the real server half over piped streams (feature 081, contracts/wire-client.md). */
class ClientServerLoopbackTest {

    private class Recorder : WebSocketConnection.Listener {
        val texts = CopyOnWriteArrayList<String>()
        val binaries = CopyOnWriteArrayList<ByteArray>()
        val failures = CopyOnWriteArrayList<Throwable>()
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        @Volatile var closeCode: Int? = null
        val got = java.util.concurrent.Semaphore(0)

        override fun onOpen(connection: WebSocketConnection) { opened.countDown() }
        override fun onText(connection: WebSocketConnection, text: String) { texts += text; got.release() }
        override fun onBinary(connection: WebSocketConnection, data: ByteArray) { binaries += data; got.release() }
        override fun onClosed(connection: WebSocketConnection, code: Int, reason: String) { closeCode = code; closed.countDown() }
        override fun onFailure(connection: WebSocketConnection, error: Throwable) { failures += error; closed.countDown() }
        fun await(count: Int = 1) = assertTrue(got.tryAcquire(count, 5, TimeUnit.SECONDS), "timed out waiting for $count messages")
    }

    /** Two pipes crossed: what the client writes the server reads, and the other way round. */
    private class Wires {
        val toServerIn = PipedInputStream(1 shl 20)
        val toServerOut = PipedOutputStream(toServerIn)
        val toClientIn = PipedInputStream(1 shl 20)
        val toClientOut = PipedOutputStream(toClientIn)
    }

    private fun thread(name: String, block: () -> Unit) = Thread(block, name).apply { isDaemon = true; start() }

    /** An echo server: text back as text, binary back as binary. */
    private class EchoServer(wires: Wires) {
        val listener = Recorder()
        lateinit var connection: WebSocketConnection
        init {
            val echo = object : WebSocketConnection.Listener by listener {
                override fun onText(connection: WebSocketConnection, text: String) { listener.onText(connection, text); connection.sendText("echo:$text") }
                override fun onBinary(connection: WebSocketConnection, data: ByteArray) { listener.onBinary(connection, data); connection.sendBinary(data) }
            }
            connection = WebSocketConnection(wires.toServerIn, wires.toClientOut, echo)
        }
    }

    @Test
    fun `client handshakes with the real server, text and binary with an 8-byte id round trip`() {
        val wires = Wires()
        val server = EchoServer(wires)
        thread("server") { server.connection.run() }
        val client = Recorder()
        val connection = ClientConnection(wires.toClientIn, wires.toServerOut, client)
        thread("client") { connection.run() }

        assertTrue(client.opened.await(5, TimeUnit.SECONDS))
        connection.sendText("hello")
        client.await()
        assertEquals(listOf("echo:hello"), client.texts)

        val attachment = ByteArray(8 + 5) { i -> if (i < 7) 0 else if (i == 7) 42 else (i * 3).toByte() }
        connection.sendBinary(attachment)
        client.await()
        assertContentEquals(attachment, client.binaries.single())
        assertContentEquals(attachment, server.listener.binaries.single())

        val big = ByteArray(200_000) { it.toByte() }
        connection.sendBinary(big)
        client.await()
        assertContentEquals(big, client.binaries.last())
    }

    @Test
    fun `a wrong Sec-WebSocket-Accept fails the handshake with the status line`() {
        val wires = Wires()
        thread("fake-server") {
            val input = wires.toServerIn
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
            wires.toClientOut.write(
                "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: AAAAAAAAAAAAAAAAAAAAAAAAAAA=\r\n\r\n".toByteArray(),
            )
            wires.toClientOut.flush()
        }
        val e = assertFailsWith<HandshakeFailedException> {
            WebSocketClientHandshake.perform(wires.toClientIn, wires.toServerOut)
        }
        assertEquals("HTTP/1.1 101 Switching Protocols", e.statusLine)
        assertTrue("Sec-WebSocket-Accept" in e.message!!)
    }

    @Test
    fun `a server that answers something else fails with its status line`() {
        val wires = Wires()
        thread("fake-server") {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(wires.toServerIn.read().toChar())
            wires.toClientOut.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".toByteArray())
            wires.toClientOut.flush()
        }
        val client = Recorder()
        val connection = ClientConnection(wires.toClientIn, wires.toServerOut, client)
        thread("client") { connection.run() }
        assertTrue(client.closed.await(5, TimeUnit.SECONDS))
        val failure = assertIs<HandshakeFailedException>(client.failures.single())
        assertEquals("HTTP/1.1 403 Forbidden", failure.statusLine)
        assertTrue("403" in failure.message!!)
    }

    @Test
    fun `the client request is a proper upgrade with a fresh random key`() {
        fun request(): String {
            val out = ByteArrayOutputStream()
            runCatching { WebSocketClientHandshake.perform(ByteArrayInputStream(ByteArray(0)), out) }
            return out.toString(Charsets.ISO_8859_1)
        }
        val a = request()
        val b = request()
        assertTrue(a.startsWith("GET / HTTP/1.1\r\n"))
        for (line in listOf("Host: localhost", "Upgrade: websocket", "Connection: Upgrade", "Sec-WebSocket-Version: 13")) assertTrue(line in a, line)
        val keyA = Regex("Sec-WebSocket-Key: (\\S+)").find(a)!!.groupValues[1]
        val keyB = Regex("Sec-WebSocket-Key: (\\S+)").find(b)!!.groupValues[1]
        assertEquals(16, Base64.decode(keyA).size)
        assertNotEquals(keyA, keyB)
    }

    @Test
    fun `client frames are masked and the server reads them, server frames are unmasked and the client reads them, a masked server frame is refused`() {
        val sink = ByteArrayOutputStream()
        FrameWriter(sink, mask = true).write(Opcode.TEXT, "mask me please".toByteArray())
        val raw = sink.toByteArray()
        assertTrue(raw[1].toInt() and 0x80 != 0, "mask bit set")
        assertTrue(String(raw, Charsets.ISO_8859_1).indexOf("mask me please") < 0, "payload is not in the clear")
        assertEquals("mask me please", String(FrameReader(ByteArrayInputStream(raw)).read()!!.payload))
        // The client half's reader refuses what a server must not send.
        assertFailsWith<WireProtocolException> { FrameReader(ByteArrayInputStream(raw), fromClient = false).read() }
        // And the server half's reader refuses an unmasked client frame.
        val plain = ByteArrayOutputStream().also { FrameWriter(it).write(Opcode.TEXT, "hi".toByteArray()) }.toByteArray()
        assertFailsWith<WireProtocolException> { FrameReader(ByteArrayInputStream(plain)).read() }
        assertEquals("hi", String(FrameReader(ByteArrayInputStream(plain), fromClient = false).read()!!.payload))
        // All three length forms mask and unmask.
        for (size in listOf(0, 125, 126, 65_535, 65_536, 100_000)) {
            val payload = ByteArray(size) { (it * 7).toByte() }
            val bytes = ByteArrayOutputStream().also { FrameWriter(it, mask = true).write(Opcode.BINARY, payload) }.toByteArray()
            assertContentEquals(payload, FrameReader(ByteArrayInputStream(bytes)).read()!!.payload, "size $size")
        }
    }

    /** A hand-driven server: handshake done by the real code, frames written and read by the test. */
    private fun fakeServer(wires: Wires, script: (FrameWriter, FrameReader) -> Unit) = thread("fake-server") {
        assertTrue(WebSocketHandshake.perform(wires.toServerIn, wires.toClientOut))
        script(FrameWriter(wires.toClientOut), FrameReader(wires.toServerIn))
    }

    @Test
    fun `fragmented messages are reassembled and a ping is answered with a masked pong`() {
        val wires = Wires()
        val pongs = CopyOnWriteArrayList<Frame>()
        val ponged = CountDownLatch(1)
        fakeServer(wires) { writer, reader ->
            writer.write(Opcode.TEXT, "one ".toByteArray(), fin = false)
            writer.write(Opcode.PING, "p".toByteArray())
            writer.write(Opcode.CONTINUATION, "two ".toByteArray(), fin = false)
            writer.write(Opcode.CONTINUATION, "three".toByteArray(), fin = true)
            writer.write(Opcode.BINARY, byteArrayOf(1, 2), fin = false)
            writer.write(Opcode.CONTINUATION, byteArrayOf(3), fin = true)
            pongs += reader.read()!!
            ponged.countDown()
        }
        val client = Recorder()
        val connection = ClientConnection(wires.toClientIn, wires.toServerOut, client)
        thread("client") { connection.run() }
        client.await(2)
        assertEquals(listOf("one two three"), client.texts)
        assertContentEquals(byteArrayOf(1, 2, 3), client.binaries.single())
        assertTrue(ponged.await(5, TimeUnit.SECONDS))
        assertEquals(Opcode.PONG, pongs.single().opcode)
        assertEquals("p", String(pongs.single().payload))
    }

    @Test
    fun `close handshake from the client reaches the server, and from the server reaches the client`() {
        run {
            val wires = Wires()
            val server = EchoServer(wires)
            thread("server") { server.connection.run() }
            val client = Recorder()
            val connection = ClientConnection(wires.toClientIn, wires.toServerOut, client)
            thread("client") { connection.run() }
            assertTrue(client.opened.await(5, TimeUnit.SECONDS))
            connection.close(1000, "bye")
            assertTrue(server.listener.closed.await(5, TimeUnit.SECONDS))
            assertEquals(1000, server.listener.closeCode)
            assertTrue(client.closed.await(5, TimeUnit.SECONDS))
            assertEquals(1000, client.closeCode)
        }
        run {
            val wires = Wires()
            val server = EchoServer(wires)
            thread("server") { server.connection.run() }
            val client = Recorder()
            val connection = ClientConnection(wires.toClientIn, wires.toServerOut, client)
            thread("client") { connection.run() }
            assertTrue(client.opened.await(5, TimeUnit.SECONDS))
            server.connection.close(1001, "going away")
            assertTrue(client.closed.await(5, TimeUnit.SECONDS))
            assertEquals(1001, client.closeCode)
        }
    }
}
