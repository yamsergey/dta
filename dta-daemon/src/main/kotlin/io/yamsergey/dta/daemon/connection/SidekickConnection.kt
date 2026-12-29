package io.yamsergey.dta.daemon.connection

import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.ErrorCodes
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.HelloResult
import io.yamsergey.dta.protocol.rpc.PROTOCOL_VERSION
import io.yamsergey.dta.protocol.rpc.RpcClient
import io.yamsergey.dta.protocol.rpc.RpcConnectionLostException
import io.yamsergey.dta.protocol.rpc.RpcErrorException
import io.yamsergey.dta.protocol.rpc.RpcTimeoutException
import io.yamsergey.dta.protocol.wire.HandshakeFailedException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Daemon side of the single duplex channel: the protocol module's own [RpcClient] over the adb-forwarded
 * TCP socket (feature 081; the same client the sidecar uses over a `LocalSocket`): correlated requests,
 * pushed events, binary continuations, hello-on-connect. The JDK WebSocket client it replaced is gone.
 */
class SidekickConnection private constructor(
    private val socket: Socket,
    private val client: RpcClient,
    override val events: SharedFlow<Event>,
    private val defaultRequestTimeout: Duration,
) : AppConnection {

    /** Why DTA cut the link while it was open; what the requests in flight on it fail with. */
    @Volatile private var cutBecause: Exception? = null

    override val hello: HelloResult get() = client.hello
    override val isOpen: Boolean get() = client.isOpen

    override suspend fun request(method: String, params: JsonObject?, timeout: Duration?): JsonElement =
        requestFull(method, params, timeout).result

    override suspend fun requestFull(method: String, params: JsonObject?, timeout: Duration?): RpcResult {
        val effective = timeout ?: defaultRequestTimeout
        val reply = try {
            client.callAsync(method, params, effective.inWholeMilliseconds).await()
        } catch (e: RpcErrorException) {
            throw SidekickRpcException(e.code, e.message ?: "error", e.details)
        } catch (e: RpcTimeoutException) {
            throw RequestTimeoutException(
                "No response to '$method' within $effective — the app may be suspended; " +
                    "bring it to the foreground and retry",
            )
        } catch (e: RpcConnectionLostException) {
            throw cutBecause ?: ConnectionLostException(e.message ?: "connection closed")
        }
        return RpcResult(result = reply.result, binaryPayloads = reply.binaries, degraded = reply.degraded)
    }

    override suspend fun cut(why: Exception) {
        // A link already lost keeps its own reason.
        if (client.isOpen) cutBecause = why
        close()
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) {
            runCatching { client.close() }
            runCatching { socket.close() }
        }
    }

    companion object {
        /**
         * The WebSocket handshake failed. No answer in time is a stalled app (D-404), and is said so. The pre-rewrite
         * 0.9.x sidekick listens on the same socket but answers plain HTTP: only when the upgrade itself got such an
         * answer is the same forward probed with GET /health, so the message names what is there (spec 001 FR-003)
         * instead of telling the user to restart an app that will never upgrade. (A current sidekick answers that probe
         * with 400 too, so the probe alone proves nothing.)
         */
        internal fun explainFailedHandshake(uri: URI, cause: Exception, selfVersion: String): ConnectException {
            // "0.10.0-SNAPSHOT (build 2026-…)" names the build; the remedy needs the version a dependency can say.
            val daemonVersion = selfVersion.substringBefore(" (build").trim()
            if (cause is RpcTimeoutException || cause is SocketTimeoutException) {
                return StalledAppException(
                    "the app did not answer at $uri (${cause.message}) — it may be stalled (a debugger breakpoint, " +
                        "a blocked or suspended process); let it run and retry",
                )
            }
            val answered = cause is HandshakeFailedException && cause.statusLine.isNotEmpty()
            val http = if (answered) runCatching { probeHttp(uri) }.getOrNull() else null
            if (http != null) {
                val (status, body) = http
                val old = runCatching {
                    val o = DtaJson.parseToJsonElement(body).jsonObject
                    if (status == 200 && o["name"]?.jsonPrimitive?.content == "ADT Sidekick") {
                        o["version"]?.jsonPrimitive?.content ?: "unknown"
                    } else null
                }.getOrNull()
                if (old != null) {
                    return VersionIncompatibleException(
                        "the app's dta-sidekick $old is an older, incompatible build; this daemon is $daemonVersion — " +
                            "remove the explicit dta-sidekick dependency from the app's build so DTA adds the matching one, " +
                            "or update it to $daemonVersion; then rebuild",
                    )
                }
                return DiagnosedConnectException(
                    "the app's DTA socket at $uri answers plain HTTP ($status) instead of the DTA channel, so it is not a " +
                        "dta-sidekick this daemon can talk to — check the app's dta-sidekick dependency and rebuild",
                )
            }
            return ConnectException(
                "cannot reach sidekick at $uri (${cause.message ?: cause.javaClass.simpleName}) — " +
                    "restart the app and retry",
            )
        }

        /** `GET /health` over a plain socket: (status, body), body up to 4 KiB; the server closes after answering. */
        private fun probeHttp(uri: URI): Pair<Int, String> {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(uri.host, uri.port), 2_000)
                socket.soTimeout = 2_000
                socket.getOutputStream().apply {
                    write("GET /health HTTP/1.1\r\nHost: ${uri.host}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    flush()
                }
                val raw = socket.getInputStream().readNBytes(64 * 1024).toString(Charsets.UTF_8)
                val status = raw.lineSequence().first().split(" ").getOrNull(1)?.toIntOrNull() ?: throw IOException("no HTTP status")
                return status to raw.substringAfter("\r\n\r\n", "").take(4096)
            }
        }

        /** As long as anyone's breakpoint. */
        val HELD: Duration = 24.hours

        /** Dials, performs hello, verifies versions and package. Throws
         * [VersionIncompatibleException] / [ConnectException] with actionable
         * messages; never returns a half-open connection. A cancelled caller closes the socket under the
         * blocked dial and the cancellation propagates (D-050). */
        suspend fun connect(
            uri: URI,
            expectedPackage: String? = null,
            clientVersion: String = "dev",
            requestTimeout: Duration = 10.seconds,
            /** How long the upgrade and the hello are waited for; [HELD] for a dial its owner never abandons (D-414). */
            helloTimeout: Duration = requestTimeout,
        ): SidekickConnection = suspendCancellableCoroutine { continuation ->
            val socket = Socket()
            continuation.invokeOnCancellation { runCatching { socket.close() } }
            Thread({
                try {
                    continuation.resume(dial(socket, uri, expectedPackage, clientVersion, requestTimeout, helloTimeout))
                } catch (t: Throwable) {
                    // A cancelled caller closed the socket under the dial: the resume is ignored.
                    if (continuation.isActive) continuation.resumeWithException(t)
                }
            }, "dta-sidekick-dial").apply { isDaemon = true; start() }
        }

        private fun dial(
            socket: Socket,
            uri: URI,
            expectedPackage: String?,
            clientVersion: String,
            requestTimeout: Duration,
            helloTimeout: Duration,
        ): SidekickConnection {
            val flow = MutableSharedFlow<Event>(extraBufferCapacity = 256)
            var client: RpcClient? = null
            try {
                try {
                    socket.connect(InetSocketAddress(uri.host, uri.port), 5_000)
                    socket.tcpNoDelay = true
                    client = RpcClient.start(
                        socket.getInputStream(), socket.getOutputStream(), "dta-daemon", clientVersion,
                        defaultTimeoutMs = requestTimeout.inWholeMilliseconds,
                        helloTimeoutMs = helloTimeout.inWholeMilliseconds,
                        onEvent = { flow.tryEmit(it) },
                    )
                } catch (e: RpcErrorException) {
                    if (e.code == ErrorCodes.VERSION_INCOMPATIBLE) {
                        val sidekickVersion = e.details?.get("sidekick")?.jsonPrimitive?.intOrNull ?: "?"
                        throw VersionIncompatibleException(
                            "sidekick protocol $sidekickVersion != daemon protocol $PROTOCOL_VERSION — " +
                                "rebuild the app with the matching dta-sidekick",
                        )
                    }
                    throw ConnectException("hello failed: ${e.message}")
                } catch (e: ConnectException) {
                    throw e
                } catch (e: Exception) {
                    if (e is HandshakeFailedException || e is IOException || e is RpcConnectionLostException || e is RpcTimeoutException) {
                        throw explainFailedHandshake(uri, e, clientVersion)
                    }
                    throw e
                }
                val helloPackage = client.hello.packageName
                if (expectedPackage != null && helloPackage != expectedPackage) {
                    throw ConnectException("wrong socket: dialed $expectedPackage but reached $helloPackage")
                }
                return SidekickConnection(socket, client, flow.asSharedFlow(), requestTimeout)
            } catch (e: Throwable) {
                runCatching { client?.close() }
                runCatching { socket.close() }
                throw e
            }
        }
    }
}
