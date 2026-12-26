package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptLogLevel

/** Receives `log(...)` output of a script. */
typealias ScriptLogSink = (level: ScriptLogLevel, handler: ScriptHandler?, message: String) -> Unit

/**
 * What a script's `push`, `conn.push` and `connections()` reach (feature 020): the WebSocket
 * injector of the process.
 */
interface ScriptHost {
    /** Cuts [connectionId] the way a network failure does (`conn.close()`); throws with the plain reason when it cannot. */
    fun close(connectionId: String)

    /** Starts a push; throws with the plain reason when it cannot start. [onFailure] hears a later failure. */
    fun push(connectionId: String, text: String?, bytes: ByteArray?, scriptId: String, handler: ScriptHandler?, delayMs: Long, onFailure: (String) -> Unit)

    /** The app's open WebSocket connections. */
    fun connections(): List<ScriptConnection>
}

/** A script that does not compile, or defines no handler; [line]/[column] are 1-based (0 = unknown). */
class ScriptCompileException(message: String, val line: Int, val column: Int) : Exception(message)

/**
 * A body offered to the script lazily (FR-012): [reader] runs only when the script asks.
 * [unreadable] says why it cannot be read (one-shot request body); it can still be replaced.
 */
class BodySource(
    val contentType: String?,
    val binary: Boolean,
    unreadable: String? = null,
    private val reader: (() -> ByteArray)?,
) {
    val unreadable: String? = unreadable ?: if (reader == null) "body cannot be read" else null
    private var cached: ByteArray? = null

    constructor(contentType: String?, binary: Boolean, reader: (() -> ByteArray)?) : this(contentType, binary, null, reader)

    fun bytes(): ByteArray = cached ?: run {
        val read = reader ?: throw IllegalStateException("${unreadable ?: "body cannot be read"}; it can still be replaced")
        read().also { cached = it }
    }
}

data class ScriptRequest(
    val url: String,
    val method: String,
    val headers: List<Header>,
    val library: String,
    val id: String?,
    val body: BodySource?,
)

data class ScriptResponse(val status: Int, val headers: List<Header>, val body: BodySource?)

data class ScriptMessage(val text: String?, val bytes: ByteArray?, val binary: Boolean) {
    companion object {
        fun text(text: String) = ScriptMessage(text, null, false)
        fun binary(bytes: ByteArray) = ScriptMessage(null, bytes, true)
    }
}

data class ScriptConnection(val url: String, val library: String, val id: String?)

/** Only the fields the script changed are non-null. */
data class RequestChange(val url: String? = null, val method: String? = null, val headers: List<Header>? = null, val body: ByteArray? = null)

data class ResponseChange(val status: Int? = null, val headers: List<Header>? = null, val body: ByteArray? = null)

data class MessageChange(val text: String? = null, val bytes: ByteArray? = null)

/** What `respond({...})` asked to answer with. */
data class ScriptedResponse(val status: Int, val headers: List<Header>, val body: ByteArray)

/** What a handler decided. */
sealed interface Effect<out T> {
    data object None : Effect<Nothing>
    data class Change<T>(val change: T) : Effect<T>
    data class Mock(val response: ScriptedResponse) : Effect<Nothing>
    data object Drop : Effect<Nothing>
}

/**
 * The outcome of one handler call. A failed call is [Effect.None] with [error]: the
 * traffic passes unchanged (FR-021).
 */
data class ScriptResult<out T>(
    val effect: Effect<T>,
    val delayMs: Long = 0,
    val scriptMs: Long = 0,
    val throttleBytesPerSecond: Long? = null,
    val error: String? = null,
    /** The script's own words for what it did (`description()`). */
    val description: String? = null,
    /** Connections the script asked to cut with `conn.close()` during a message handler; the adapter cuts them after recording. */
    val closes: List<String> = emptyList(),
    /** `hold()`: how long after its arrival the incoming message is to be delivered; part of [delayMs]. */
    val holdMs: Long = 0,
    /** One entry per script of the chain that ran (protocol 4); the chain's result carries them, a single call's does not. */
    val parts: List<ScriptPart> = emptyList(),
)

/** Which script of the list: what an intervention record and the counters name. */
data class ScriptRef(val id: String, val name: String, val origin: io.yamsergey.dta.protocol.network.ScriptOrigin)

/** One script's share of a chain's result. */
data class ScriptPart(val script: ScriptRef, val handler: ScriptHandler, val result: ScriptResult<*>)
