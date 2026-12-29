package io.yamsergey.dta.daemon.connection

import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.HelloResult
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration

/** Connect-path failure with an actionable message (discovery contract §5). */
open class ConnectException(message: String) : Exception(message)

/** The message already says what is wrong (a stalled app, a foreign socket): no "is it built with DTA?" after it (D-404). */
open class DiagnosedConnectException(message: String) : ConnectException(message)

/** The app runs and did not answer the dial: it may be stalled. Never worded as "start it" or "open it again" (D-412). */
class StalledAppException(message: String) : DiagnosedConnectException(message)

/** The app is there and did not answer: a dial that was never answered, or a request that timed out on a held link. */
fun Throwable.isStall(): Boolean = this is StalledAppException || this is RequestTimeoutException

/** Protocol versions differ; message names both and the remedy (SC-002). */
class VersionIncompatibleException(message: String) : ConnectException(message)

/** The link died; in-flight requests fail with this (FR-009). */
class ConnectionLostException(message: String) : Exception(message)

/** A request exceeded its timeout while the link stayed up (spec edge case:
 * suspended app). The connection itself remains usable. */
class RequestTimeoutException(message: String) : Exception(message)

/** Sidekick answered with a structured error (contract §7). */
class SidekickRpcException(val code: Int, message: String, val details: JsonObject? = null) :
    Exception(message)

/** A response in full: JSON result plus any binary continuation frames and
 * degradation markers (wire contract §2, §4). */
data class RpcResult(
    val result: JsonElement,
    val binaryPayloads: List<ByteArray> = emptyList(),
    val degraded: List<io.yamsergey.dta.protocol.rpc.DegradationMarker>? = null,
)

/** A verified duplex link to one app's sidekick. */
interface AppConnection {
    val hello: HelloResult
    val events: SharedFlow<Event>
    val isOpen: Boolean

    suspend fun request(method: String, params: JsonObject? = null, timeout: Duration? = null): JsonElement

    /** Like [request] but surfaces binary payloads and degradation markers. */
    suspend fun requestFull(method: String, params: JsonObject? = null, timeout: Duration? = null): RpcResult =
        RpcResult(result = request(method, params, timeout))

    suspend fun close()

    /** Closes the link for a reason: the requests in flight on it fail with [why], not as if the app had dropped them. */
    suspend fun cut(why: Exception) = close()
}

/** What is said of an app that is there and does not answer. */
const val STALLED_REASON = "the app did not answer; it may be stalled"
