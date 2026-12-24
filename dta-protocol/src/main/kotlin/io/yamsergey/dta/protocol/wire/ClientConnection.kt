package io.yamsergey.dta.protocol.wire

import java.io.InputStream
import java.io.OutputStream

/**
 * Client side of a WebSocket session over a pair of streams (feature 081): dials the opening handshake,
 * masks every frame it writes, accepts the server's unmasked frames. Same fragment reassembly, ping/pong
 * and close handling as [WebSocketConnection], which it drives in client mode. A failed handshake reaches
 * the listener as [HandshakeFailedException].
 */
class ClientConnection(
    input: InputStream,
    output: OutputStream,
    listener: WebSocketConnection.Listener,
    maxPayloadBytes: Long = MAX_FRAME_PAYLOAD_BYTES,
) {
    private val connection = WebSocketConnection(input, output, listener, maxPayloadBytes, clientMode = true)

    /** Blocking: handshake, then frames until close or EOF. Run on the thread that owns the connection. */
    fun run() = connection.run()

    fun sendText(text: String) = connection.sendText(text)

    fun sendBinary(data: ByteArray) = connection.sendBinary(data)

    fun close(code: Int = 1000, reason: String = "") = connection.close(code, reason)
}
