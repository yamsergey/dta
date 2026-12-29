package io.yamsergey.dta.client

import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.ops.DaemonEvents
import io.yamsergey.dta.protocol.ops.DaemonHello
import io.yamsergey.dta.protocol.ops.DaemonHelloResult
import io.yamsergey.dta.protocol.ops.DaemonMethods
import io.yamsergey.dta.protocol.ops.ReplaceParams
import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.ops.VersionIdentity
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.Message
import io.yamsergey.dta.protocol.rpc.Request
import io.yamsergey.dta.protocol.rpc.Response
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The daemon answered with an error: a client error code (`ClientErrorCodes`, `ErrorCodes`), a message naming the next step, data. */
class DaemonCallException(val code: Int, message: String, val data: JsonObject? = null) : Exception(message)

/** The connection to the daemon ended; [reason] says why (replaced, stopping, lost). */
class DaemonGoneException(val reason: String) : Exception(reason)

/**
 * One connection to the daemon process (feature 008): JDK WebSocket client, the same
 * JSON-RPC envelope as the sidekick channel, `daemon.hello` on connect.
 */
class DaemonClient private constructor(private val timeout: Duration) {
    private lateinit var socket: WebSocket
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<Response>>()
    internal val pendingForTest: ConcurrentHashMap<Long, CompletableDeferred<Response>> get() = pending
    private val ids = AtomicLong(0)
    private val events = EventHub()
    private val gone = MutableStateFlow<String?>(null)

    @Volatile
    var goneReason: String? = null
        private set

    /** The `daemon.replaced` or `daemon.stopping` event that ended the connection; null when it just dropped. */
    @Volatile
    var endedBy: Event? = null
        private set

    /** Suspends until the connection ends, for any reason; returns [goneReason]. */
    suspend fun awaitGone(): String = gone.filterNotNull().first()

    lateinit var daemon: DaemonHelloResult
        private set

    /** Runs a catalog operation; [params] may include `device` and `app`. */
    suspend fun call(operation: String, params: JsonObject? = null, timeout: Duration = this.timeout): Selected =
        DtaJson.decodeFromJsonElement(Selected.serializer(), request(operation, params, timeout))

    /** Raw request for lifecycle methods. */
    suspend fun request(method: String, params: JsonObject?, timeout: Duration = this.timeout): JsonElement {
        goneReason?.let { throw DaemonGoneException(it) }
        val id = ids.incrementAndGet()
        val deferred = CompletableDeferred<Response>()
        pending[id] = deferred
        try {
            send(DtaJson.encodeToString(Message.serializer(), Request(id, method, params))).await()
            val response = try {
                awaitAnswer(id, deferred, timeout)
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Feature 071: the caller went away; the daemon stops the work too.
                if (method != DaemonMethods.REQUEST_CANCEL) runCatching { send(DtaJson.encodeToString(Message.serializer(), Request(ids.incrementAndGet(), DaemonMethods.REQUEST_CANCEL, buildJsonObject { put("id", id) }))) }
                throw e
            }
            response.error?.let { throw DaemonCallException(it.code, it.message, it.details) }
            return response.result ?: JsonObject(emptyMap())
        } finally {
            pending.remove(id)
        }
    }

    /** The answer to request [id]; the request is given up after [timeout]. */
    internal suspend fun awaitAnswer(id: Long, deferred: CompletableDeferred<Response>, timeout: Duration): Response {
        try {
            while (true) {
                val before = progress[id] ?: 0
                kotlinx.coroutines.withTimeoutOrNull(timeout) { deferred.await() }?.let { return it }
                // D-418: nothing more of it was done in all that time; a request that gets on is waited for.
                if ((progress[id] ?: 0) == before) return withTimeout(Duration.ZERO) { deferred.await() }
            }
        } finally {
            progress.remove(id)
        }
    }

    /** Request id to how many times the daemon said it is getting on. */
    private val progress = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /**
     * Network entries of one app as they happen. Each element is the event's data
     * (`subscription`, `device`, `app`, `event`, optional `degraded`), or, when any client
     * cleared the app's history, `cleared` and `by` instead of `event`. The flow ends with
     * [DaemonGoneException] when the daemon is replaced or stops, or the stream ends.
     */
    fun networkEvents(params: JsonObject): Flow<JsonObject> = subscription(DaemonMethods.NETWORK_SUBSCRIBE, DaemonMethods.NETWORK_UNSUBSCRIBE, setOf(DaemonEvents.NETWORK_ENTRY, DaemonEvents.NETWORK_CLEARED), params)

    /**
     * App connection changes (`apps.watch`, feature 009). The first element is
     * `{"selection": Selected}` whose result holds the current `apps` per watched device; then
     * each `app.connection` event's data (`device`, `app`, `state`, `reason`, `subscription`).
     * Ends with [DaemonGoneException] when the daemon is replaced or stops.
     */
    fun appEvents(params: JsonObject): Flow<JsonObject> = subscription(DaemonMethods.APPS_SUBSCRIBE, DaemonMethods.APPS_UNSUBSCRIBE, setOf(DaemonEvents.APP_CONNECTION), params)

    /**
     * Feature 073: the connected clients (`daemon.clients`): the first element is `{"selection": Selected}` whose result
     * holds `clients`; then each change's data (`subscription`, `clients`), pushed as it happens.
     */
    fun clientEvents(): Flow<JsonObject> =
        subscription(DaemonMethods.CLIENTS_SUBSCRIBE, DaemonMethods.CLIENTS_UNSUBSCRIBE, setOf(DaemonEvents.CLIENTS), JsonObject(emptyMap()))

    /**
     * The agents' redaction setting (`agents.redaction.watch`, the plugin's own connection only): the first element is
     * `{"selection": Selected}` whose result holds `redaction`; then each change's data (`subscription`, `redaction`), pushed as it happens.
     */
    fun redactionEvents(): Flow<JsonObject> =
        subscription(DaemonMethods.AGENTS_REDACTION_SUBSCRIBE, DaemonMethods.AGENTS_REDACTION_UNSUBSCRIBE, setOf(DaemonEvents.AGENTS_REDACTION), JsonObject(emptyMap()))

    /**
     * Where history is kept (`network.storage.watch`, the plugin's own connection only): the first element is
     * `{"selection": Selected}` whose result holds the `network.storage` answer; then each change's data (`subscription`, `storage`).
     */
    fun storageEvents(): Flow<JsonObject> =
        subscription(DaemonMethods.NETWORK_STORAGE_SUBSCRIBE, DaemonMethods.NETWORK_STORAGE_UNSUBSCRIBE, setOf(DaemonEvents.NETWORK_STORAGE), JsonObject(emptyMap()))

    /**
     * The app's timeline as it happens (`timeline.watch`, features 015/016). The first element is
     * `{"selection": Selected}`; then each `timeline.event`'s data (`subscription`, `device`, `app`, `event`).
     */
    fun timelineEvents(params: JsonObject): Flow<JsonObject> =
        subscription(DaemonMethods.TIMELINE_SUBSCRIBE, DaemonMethods.TIMELINE_UNSUBSCRIBE, setOf(DaemonEvents.TIMELINE_EVENT), params)

    /**
     * Feature 057: the app's screen-change signal while collected. The first element is
     * `{"selection": Selected}`; then `layout.changed` data (`at`, `reasons`) and `layout.signal`
     * data (`state`, `reason`), each with `subscription`, `device`, `app`.
     */
    fun layoutChanges(params: JsonObject): Flow<JsonObject> =
        subscription(DaemonMethods.LAYOUT_SUBSCRIBE, DaemonMethods.LAYOUT_UNSUBSCRIBE, setOf(DaemonEvents.LAYOUT_CHANGED, DaemonEvents.LAYOUT_SIGNAL), params)

    /** Feature 055: the app's shared layout selection (event data: `selection`, `by`), now and at every change. */
    fun selectionChanges(params: JsonObject): Flow<JsonObject> =
        subscription(DaemonMethods.SELECTION_SUBSCRIBE, DaemonMethods.SELECTION_UNSUBSCRIBE, setOf(DaemonEvents.LAYOUT_SELECTION), params)

    /**
     * Spec 081: the app's network script list at every change (`network.script.watch`). The first element is
     * `{"selection": Selected}`; then each `network.script.changed` event's data (`scripts`).
     */
    fun scriptChanges(params: JsonObject): Flow<JsonObject> =
        subscription(DaemonMethods.SCRIPT_SUBSCRIBE, DaemonMethods.SCRIPT_UNSUBSCRIBE, setOf(DaemonEvents.SCRIPTS_CHANGED), params)

    private fun subscription(subscribe: String, unsubscribe: String, eventNames: Set<String>, params: JsonObject): Flow<JsonObject> = callbackFlow {
        // Listen before asking: the subscription's first events (a history replay) may follow the
        // answer at once, before a collector started afterwards would be listening.
        val early = kotlinx.coroutines.channels.Channel<Event>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val listening = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { events.flow.collect { early.send(it) } }
        // D-183: a collector cancelled while the daemon answers must still learn the subscription's id and end it: the daemon
        // registered it before it answered, and a cancelled request leaves no id to unsubscribe (the watch ran for nobody).
        // The request is bounded by its own timeout.
        val subscribed = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { DtaJson.decodeFromJsonElement(Selected.serializer(), request(subscribe, params)) }
        val id = (subscribed.result.jsonObject["subscription"] as JsonPrimitive).content
        if (!kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.isActive) {
            listening.cancel()
            runCatching { send(DtaJson.encodeToString(Message.serializer(), Request(ids.incrementAndGet(), unsubscribe, buildJsonObject { put("subscription", id) }))) }
            throw kotlinx.coroutines.CancellationException("cancelled while subscribing")
        }
        send(buildJsonObject { put("selection", DtaJson.encodeToJsonElement(Selected.serializer(), subscribed)) })
        val job = launch {
            for (event in early) {
                val data = event.data as? JsonObject
                when (event.name) {
                    in eventNames -> if ((data?.get("subscription") as? JsonPrimitive)?.content == id) send(data)
                    DaemonEvents.REPLACED, DaemonEvents.STOPPING -> close(DaemonGoneException(describe(event)))
                }
            }
        }
        // A connection that drops without a lifecycle event (the daemon was killed) ends the stream too.
        val dropped = launch { close(DaemonGoneException(gone.filterNotNull().first())) }
        awaitClose {
            listening.cancel()
            job.cancel()
            dropped.cancel()
            runCatching { send(DtaJson.encodeToString(Message.serializer(), Request(ids.incrementAndGet(), unsubscribe, buildJsonObject { put("subscription", id) }))) }
        }
    }

    /**
     * Feature 071 (the find contract): a streamed search. The first element is `{"selection": Selected}`
     * (its result holds `stream`), then each `network.found` event's data (FoundEvent) until one with a
     * final state; then the flow ends. After each event is taken, [grant] rows of credit go back (by
     * default as many as it brought): a collector that is slow slows the search. Cancelling the flow
     * stops the search.
     */
    fun find(params: JsonObject, window: Int = 500, grant: (JsonObject) -> Int = { e -> (e["items"] as? kotlinx.serialization.json.JsonArray)?.size ?: 0 }): Flow<JsonObject> = callbackFlow<JsonObject> {
        val early = kotlinx.coroutines.channels.Channel<Event>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val listening = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { events.flow.collect { early.send(it) } }
        val started = DtaJson.decodeFromJsonElement(Selected.serializer(), request(DaemonMethods.NETWORK_FIND, JsonObject(params + ("window" to JsonPrimitive(window)))))
        val id = (started.result.jsonObject["stream"] as JsonPrimitive).content
        var ended = false
        send(buildJsonObject { put("selection", DtaJson.encodeToJsonElement(Selected.serializer(), started)) })
        val job = launch {
            for (event in early) {
                val data = event.data as? JsonObject
                when (event.name) {
                    DaemonEvents.NETWORK_FOUND -> if (data != null && (data["stream"] as? JsonPrimitive)?.content == id) {
                        send(data)
                        val state = (data["state"] as? JsonPrimitive)?.content
                        if (state != "searching" && state != "waiting") { ended = true; close(); return@launch }
                        val n = grant(data)
                        if (n > 0) findMore(id, n)
                    }
                    DaemonEvents.REPLACED, DaemonEvents.STOPPING -> close(DaemonGoneException(describe(event)))
                }
            }
        }
        val dropped = launch { close(DaemonGoneException(gone.filterNotNull().first())) }
        awaitClose {
            listening.cancel()
            job.cancel()
            dropped.cancel()
            if (!ended) runCatching { send(DtaJson.encodeToString(Message.serializer(), Request(ids.incrementAndGet(), DaemonMethods.NETWORK_FIND_STOP, buildJsonObject { put("stream", id) }))) }
        }
    }.buffer(kotlinx.coroutines.channels.Channel.RENDEZVOUS)

    /** Feature 071: [n] more rows for stream [stream] (a caller that keeps its own credit, see [find]'s grant). */
    fun findMore(stream: String, n: Int) {
        runCatching { send(DtaJson.encodeToString(Message.serializer(), Request(ids.incrementAndGet(), DaemonMethods.NETWORK_FIND_MORE, buildJsonObject { put("stream", stream); put("n", n) }))) }
    }

    /** Lifecycle events (`daemon.replaced`, `daemon.stopping`) and every other push. */
    val allEvents: Flow<Event> get() = events.flow

    suspend fun close() {
        runCatching { sends.enqueue { socket.sendClose(WebSocket.NORMAL_CLOSURE, "bye") }.await() }
        lost("closed")
    }

    private fun describe(event: Event): String {
        val data = event.data as? JsonObject
        return when (event.name) {
            DaemonEvents.REPLACED -> {
                val by = data?.get("by")?.let { DtaJson.decodeFromJsonElement(VersionIdentity.serializer(), it) }
                "the DTA daemon was replaced by a newer version${by?.let { " (${it.display})" } ?: ""}"
            }
            else -> "the DTA daemon stopped: ${(data?.get("reason") as? JsonPrimitive)?.content ?: "no reason given"}"
        }
    }

    private val sends = io.yamsergey.dta.protocol.wire.SendQueue()

    private fun send(text: String) = sends.enqueue { socket.sendText(text, true) }

    private fun lost(reason: String) {
        if (goneReason != null) return
        goneReason = reason
        gone.value = reason
        pending.values.forEach { it.completeExceptionally(DaemonGoneException(reason)) }
        pending.clear()
    }

    /** One decoded message from the socket: a response goes to its caller, an event to the hub. */
    internal fun deliver(message: Message?) {
        when (message) {
            is Response -> pending[message.id]?.complete(message)
            is Event -> {
                if (message.name == DaemonEvents.REQUEST_PROGRESS) {
                    (((message.data as? JsonObject)?.get("id")) as? JsonPrimitive)?.content?.toLongOrNull()
                        ?.takeIf { pending.containsKey(it) }?.let { progress.merge(it, 1L, Long::plus) }
                } else if (message.name == DaemonEvents.REPLACED || message.name == DaemonEvents.STOPPING) {
                    // D-065: the first word ends it; a replaced daemon's stop follows its replacement.
                    if (endedBy == null) endedBy = message
                    events.publish(message)
                    lost(describe(message))
                } else {
                    events.publish(message)
                }
            }
            else -> Unit
        }
    }

    private inner class Listener : WebSocket.Listener {
        private val text = StringBuilder()

        override fun onOpen(webSocket: WebSocket) = webSocket.request(1)

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            text.append(data)
            if (last) {
                val message = runCatching { DtaJson.decodeFromString(Message.serializer(), text.toString()) }.getOrNull()
                text.setLength(0)
                deliver(message)
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            lost(goneReason ?: "the DTA daemon closed the connection ($statusCode${if (reason.isBlank()) "" else ": $reason"})")
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            lost("lost the connection to the DTA daemon (${error.message ?: error.javaClass.simpleName})")
        }
    }

    companion object {
        internal fun forTest(): DaemonClient = DaemonClient(1.minutes)
        const val CLI_NAME = "dta CLI"

        /** Dials [port] with [token] and says hello; throws [DaemonCallException] or an IO error. */
        suspend fun connect(
            port: Int,
            token: String,
            kind: ClientKind,
            identity: VersionIdentity,
            timeout: Duration = 2.minutes,
            /** Feature 073: what the client calls itself; the CLI says "dta CLI" when this is not given. */
            name: String? = null,
        ): DaemonClient {
            val client = DaemonClient(timeout)
            client.socket = HttpClient.newHttpClient().newWebSocketBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(3))
                .header("Authorization", "Bearer $token")
                .buildAsync(URI("ws://127.0.0.1:$port/"), client.Listener())
                // The handshake too: a daemon that accepts but never answers (stopped, hung) must not hang the client.
                .let { future -> kotlinx.coroutines.withTimeout(10.seconds) { future.await() } }
            try {
                val hello = client.request(
                    DaemonMethods.HELLO,
                    DtaJson.encodeToJsonElement(DaemonHello.serializer(), DaemonHello(kind, identity, name ?: if (kind == ClientKind.CLI) CLI_NAME else null)).jsonObject,
                    5.seconds,
                )
                client.daemon = DtaJson.decodeFromJsonElement(DaemonHelloResult.serializer(), hello)
                return client
            } catch (e: Exception) {
                runCatching { client.close() }
                throw e
            }
        }

        fun replaceParams(by: VersionIdentity): JsonObject = DtaJson.encodeToJsonElement(ReplaceParams.serializer(), ReplaceParams(by)).jsonObject
    }
}
