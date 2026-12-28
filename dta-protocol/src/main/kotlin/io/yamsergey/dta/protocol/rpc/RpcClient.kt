package io.yamsergey.dta.protocol.rpc

import io.yamsergey.dta.protocol.wire.ClientConnection
import io.yamsergey.dta.protocol.wire.WebSocketConnection
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/** The server answered a request with a structured error (contract §7). */
class RpcErrorException(val code: Int, message: String, val details: JsonObject? = null) : Exception(message)

/** The link died (or never opened); every request in flight fails with this. */
class RpcConnectionLostException(message: String) : Exception(message)

/** No response within the call's timeout; the link stays up and usable. */
class RpcTimeoutException(message: String) : Exception(message)

/** A response in full: the JSON result, binary attachments in order (reassembled per request id), degradation markers. */
class RpcReply(
    val result: JsonElement,
    val binaries: List<ByteArray> = emptyList(),
    val degraded: List<DegradationMarker>? = null,
)

/**
 * The client half of the DTA channel (feature 081): hello on start, ids from a
 * counter, a pending map, a timeout per call, events to a listener, binary attachments reassembled per
 * request id. Runs over any pair of streams (the daemon's adb-forwarded TCP socket, the sidecar's
 * `LocalSocket`). No third-party library: JDK threads and futures only (Android API 24 safe).
 */
class RpcClient private constructor(
    private val defaultTimeoutMs: Long,
    private val onEvent: (Event) -> Unit,
    private val onLost: (String) -> Unit,
) : Closeable {

    private class Pending {
        val future = CompletableFuture<RpcReply>()
        private var response: Response? = null
        private val binaries = mutableListOf<ByteArray>()

        @Synchronized
        fun onResponse(incoming: Response) {
            response = incoming
            maybeComplete()
        }

        @Synchronized
        fun onBinary(payload: ByteArray) {
            binaries += payload
            maybeComplete()
        }

        private fun maybeComplete() {
            val current = response ?: return
            val expected = current.binary?.frames ?: 0
            if (current.error != null || binaries.size >= expected) {
                val error = current.error
                if (error != null) future.completeExceptionally(RpcErrorException(error.code, error.message, error.details))
                else future.complete(RpcReply(current.result ?: JsonNull, binaries.toList(), current.degraded))
            }
        }
    }

    private val ids = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, Pending>()
    private val timers = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "dta-rpc-client-timer").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }

    private lateinit var connection: ClientConnection
    private val opened = CountDownLatch(1)

    @Volatile private var open = false
    @Volatile private var lossReason: String? = null
    @Volatile private var openFailure: Throwable? = null

    /** The server's answer to hello; set before [start] returns. */
    lateinit var hello: HelloResult
        private set

    val isOpen: Boolean get() = open

    /** Why the link ended; null while it is open. */
    val lostBecause: String? get() = lossReason

    /**
     * Sends [method] and answers with a future that fails with [RpcErrorException] (server error),
     * [RpcTimeoutException] (no answer in [timeoutMs]) or [RpcConnectionLostException].
     */
    fun callAsync(method: String, params: JsonObject? = null, timeoutMs: Long = defaultTimeoutMs): CompletableFuture<RpcReply> {
        if (!open) return CompletableFuture<RpcReply>().also { it.completeExceptionally(RpcConnectionLostException(lossReason ?: "connection closed")) }
        val id = ids.incrementAndGet()
        val entry = Pending()
        pending[id] = entry
        val timer = timers.schedule({
            if (pending.remove(id) != null) {
                entry.future.completeExceptionally(
                    RpcTimeoutException("No response to '$method' within ${timeoutMs} ms — the app may be suspended; bring it to the foreground and retry"),
                )
            }
        }, timeoutMs, TimeUnit.MILLISECONDS)
        entry.future.whenComplete { _, _ -> pending.remove(id); timer.cancel(false) }
        try {
            connection.sendText(DtaJson.encodeToString(Message.serializer(), Request(id, method, params)))
        } catch (e: Exception) {
            pending.remove(id)
            entry.future.completeExceptionally(RpcConnectionLostException(lossReason ?: "send failed: ${e.message ?: e.javaClass.simpleName}"))
        }
        return entry.future
    }

    /** Blocking [callAsync]; throws the same exceptions unwrapped. */
    fun call(method: String, params: JsonObject? = null, timeoutMs: Long = defaultTimeoutMs): RpcReply = try {
        callAsync(method, params, timeoutMs).get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    override fun close() {
        if (open) {
            open = false
            lossReason = lossReason ?: CLOSED_HERE
            runCatching { connection.close(1000, "bye") }
        }
        failAll(lossReason ?: CLOSED_HERE)
        timers.shutdownNow()
    }

    private fun failAll(reason: String) {
        val waiting = pending.values.toList()
        pending.clear()
        waiting.forEach { it.future.completeExceptionally(RpcConnectionLostException(reason)) }
    }

    private fun lost(reason: String) {
        if (lossReason == null) lossReason = reason
        val wasOpen = open
        open = false
        failAll(lossReason ?: reason)
        if (wasOpen) onLost(lossReason ?: reason)
    }

    private fun handleText(text: String) {
        val message = try {
            DtaJson.decodeFromString(Message.serializer(), text)
        } catch (_: SerializationException) {
            return
        } catch (_: IllegalArgumentException) {
            return
        }
        when (message) {
            // Unknown id = a late response after a timeout: ignored (contract §2).
            is Response -> pending[message.id]?.onResponse(message)
            is Event -> onEvent(message)
            is Request -> Unit // the sidekick never issues requests
        }
    }

    private fun handleBinary(frame: ByteArray) {
        if (frame.size < 8) return
        var id = 0L
        for (i in 0 until 8) id = (id shl 8) or (frame[i].toLong() and 0xFF)
        pending[id]?.onBinary(frame.copyOfRange(8, frame.size))
    }

    private val listener = object : WebSocketConnection.Listener {
        override fun onOpen(connection: WebSocketConnection) {
            open = true
            opened.countDown()
        }

        override fun onText(connection: WebSocketConnection, text: String) = handleText(text)

        override fun onBinary(connection: WebSocketConnection, data: ByteArray) = handleBinary(data)

        override fun onClosed(connection: WebSocketConnection, code: Int, reason: String) {
            lost("app disconnected (close $code${if (reason.isBlank()) "" else ": $reason"})")
            opened.countDown()
        }

        override fun onFailure(connection: WebSocketConnection, error: Throwable) {
            if (opened.count > 0L && openFailure == null) openFailure = error
            lost("app disconnected (${error.message ?: error.javaClass.simpleName})")
            opened.countDown()
        }
    }

    companion object {
        /** What a request still waiting is told when its own side closes the link; a side that knows why says that instead. */
        private const val CLOSED_HERE = "DTA closed its connection to the app before it answered; retry"

        /**
         * Runs the opening handshake and `hello` over [input]/[output] and answers a client ready for calls.
         * [helloTimeoutMs] bounds the handshake plus hello. Throws the handshake's
         * [io.yamsergey.dta.protocol.wire.HandshakeFailedException], [RpcErrorException] (a refused hello, e.g.
         * [ErrorCodes.VERSION_INCOMPATIBLE]), [RpcTimeoutException] or [RpcConnectionLostException]; the streams
         * are not closed by a failed start (the caller owns them).
         */
        fun start(
            input: InputStream,
            output: OutputStream,
            clientName: String,
            clientVersion: String,
            defaultTimeoutMs: Long = 10_000,
            helloTimeoutMs: Long = 10_000,
            onEvent: (Event) -> Unit = {},
            onLost: (String) -> Unit = {},
        ): RpcClient {
            val client = RpcClient(defaultTimeoutMs, onEvent, onLost)
            client.connection = ClientConnection(input, BufferedOutputStream(output), client.listener)
            val reader = Thread({ client.connection.run() }, "dta-rpc-client-reader").apply { isDaemon = true }
            reader.start()
            try {
                if (!client.opened.await(helloTimeoutMs, TimeUnit.MILLISECONDS)) {
                    throw RpcTimeoutException("No WebSocket upgrade within $helloTimeoutMs ms")
                }
                client.openFailure?.let { throw it }
                if (!client.open) throw RpcConnectionLostException(client.lossReason ?: "connection closed")
                val params = DtaJson.encodeToJsonElement(
                    HelloParams.serializer(),
                    HelloParams(PROTOCOL_VERSION, clientName, clientVersion),
                ) as JsonObject
                val reply = client.call("hello", params, helloTimeoutMs)
                client.hello = DtaJson.decodeFromJsonElement(HelloResult.serializer(), reply.result)
                return client
            } catch (e: Throwable) {
                runCatching { client.close() }
                throw e
            }
        }
    }
}
