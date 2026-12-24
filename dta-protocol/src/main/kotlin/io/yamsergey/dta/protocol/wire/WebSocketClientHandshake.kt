package io.yamsergey.dta.protocol.wire

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The server did not upgrade; [statusLine] is what it answered instead (empty when it closed without answering). */
class HandshakeFailedException(message: String, val statusLine: String) : IOException(message)

/**
 * Client half of the RFC 6455 opening handshake, hand-rolled for the same reason as the server half
 * (no WebSocket library in anything that ships into a host app).
 */
object WebSocketClientHandshake {
    private const val MAX_HEADER_BYTES = 16 * 1024

    /**
     * Sends the upgrade request and checks the answer: `101` and `Sec-WebSocket-Accept` equal to
     * [WebSocketHandshake.acceptKeyFor] of our key. Reads the answer byte by byte, never past the header
     * terminator (frame bytes may follow). Throws [HandshakeFailedException] naming the server's status line.
     */
    fun perform(
        input: InputStream,
        output: OutputStream,
        host: String = "localhost",
        random: java.util.Random = java.security.SecureRandom(),
    ) {
        val keyBytes = ByteArray(16).also { random.nextBytes(it) }
        val key = Base64.encode(keyBytes)
        val request = "GET / HTTP/1.1\r\n" +
            "Host: $host\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            "\r\n"
        output.write(request.toByteArray(Charsets.ISO_8859_1))
        output.flush()

        val head = readHead(input) ?: throw HandshakeFailedException("the server closed the connection without answering the upgrade", "")
        val lines = head.split("\r\n").filter { it.isNotEmpty() }
        val statusLine = lines.firstOrNull().orEmpty()
        val parts = statusLine.split(" ")
        if (parts.size < 2 || parts[1] != "101") {
            throw HandshakeFailedException("the server did not upgrade to WebSocket: $statusLine", statusLine)
        }
        val headers = lines.drop(1).mapNotNull { line ->
            val idx = line.indexOf(':')
            if (idx <= 0) null else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
        }.toMap()
        val accept = headers["sec-websocket-accept"]
        if (accept != WebSocketHandshake.acceptKeyFor(key)) {
            throw HandshakeFailedException("the server's Sec-WebSocket-Accept is wrong or missing: $statusLine", statusLine)
        }
    }

    private fun readHead(input: InputStream): String? {
        val buffer = StringBuilder()
        while (buffer.length < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            buffer.append(b.toChar())
            if (buffer.length >= 4 && buffer.endsWith("\r\n\r\n")) return buffer.toString()
        }
        return null
    }
}
