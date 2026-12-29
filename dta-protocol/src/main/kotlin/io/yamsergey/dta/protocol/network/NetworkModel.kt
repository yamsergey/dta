package io.yamsergey.dta.protocol.network

import io.yamsergey.dta.protocol.rpc.CapabilityStatus
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire shapes of the `network` capability (feature 004, its data model). HTTP
 * exchanges, WebSocket connections and WebSocket messages are kinds of one entry,
 * listed together (FR-001). Ids are strings, stable across process runs.
 */

@Serializable
data class Header(val name: String, val value: String)

@Serializable
enum class HttpState {
    @SerialName("pending") PENDING,
    @SerialName("complete") COMPLETE,
    @SerialName("failed") FAILED,
    @SerialName("process-ended") PROCESS_ENDED,
}

@Serializable
enum class WsState {
    @SerialName("connecting") CONNECTING,
    @SerialName("open") OPEN,
    @SerialName("closed") CLOSED,
    @SerialName("failed") FAILED,
    @SerialName("process-ended") PROCESS_ENDED,
}

@Serializable
enum class Direction {
    @SerialName("out") OUT,
    @SerialName("in") IN,
}

@Serializable
enum class MessageOpcode {
    @SerialName("text") TEXT,
    @SerialName("binary") BINARY,
}

@Serializable
enum class BodyPart {
    @SerialName("request") REQUEST,
    @SerialName("response") RESPONSE,
    @SerialName("message") MESSAGE,
    /** Feature 005: the request as the app built it, when a script changed it. */
    @SerialName("app-request") APP_REQUEST,
    /** Feature 005: the response as delivered to the app, when a script changed it. */
    @SerialName("app-response") APP_RESPONSE,
    /** Feature 005: a message as the app sent or received it, when a script changed it. */
    @SerialName("app-message") APP_MESSAGE,
}

/** How much of a body is stored; anything but [COMPLETE] carries a reason (FR-017). */
@Serializable
enum class Completeness {
    /** Every byte that crossed the app boundary is stored. */
    @SerialName("complete") COMPLETE,
    /** The per-body bound was hit; storedBytes is the bound. */
    @SerialName("truncated") TRUNCATED,
    /** The app stopped reading, or the stream closed early. */
    @SerialName("partially-observed") PARTIALLY_OBSERVED,
    /** Not observable without changing app behavior (FR-018). */
    @SerialName("omitted") OMITTED,
    /** Stored bytes were lost (eviction, I/O failure, storage unavailable). */
    @SerialName("dropped") DROPPED,
    /**
     * Feature 023: the app closed the body without reading it (SDKs reading only the status,
     * `Unit` API calls); what the close let DTA take is stored. Not a capture gap: DTA saw all
     * the app saw, so nothing marks it.
     */
    @SerialName("not-read") NOT_READ,
    ;

    /** Part of the body the app saw is missing from the capture: marked incomplete everywhere. */
    val isGap: Boolean get() = this != COMPLETE && this != NOT_READ
}

@Serializable
data class BodyInfo(
    val part: BodyPart,
    /** Wire bytes on the device (still Content-Encoded). */
    val storedBytes: Long,
    val declaredBytes: Long? = null,
    val contentType: String? = null,
    /** Wire Content-Encoding (gzip, deflate, br, …). */
    val encoding: String? = null,
    val binary: Boolean = false,
    val completeness: Completeness,
    val completenessReason: String? = null,
    /** At most [PREVIEW_CHARS] of decoded text; null for binary. */
    val preview: String? = null,
) {
    init {
        require(completeness == Completeness.COMPLETE || completenessReason != null) {
            "BodyInfo $part with completeness $completeness requires a reason (no silent degradation)"
        }
    }

    /**
     * The body's text when the preview is all of it (complete, not encoded, not binary, and the
     * same size), else null: what a live event can match body filters against without the host copy.
     */
    fun wholeText(): String? {
        val text = preview ?: return null
        if (binary || completeness != Completeness.COMPLETE || !(encoding == null || encoding.equals("identity", true))) return null
        return text.takeIf { it.toByteArray(Charsets.UTF_8).size.toLong() == storedBytes }
    }

    companion object {
        const val PREVIEW_CHARS = 256
    }
}

@Serializable
enum class InitiatorSite {
    /** Synchronous call (execute, URLConnection use). */
    @SerialName("call") CALL,
    /** Where an asynchronous call was scheduled, not the worker that ran it. */
    @SerialName("enqueue") ENQUEUE,
    /** An outgoing WebSocket message. */
    @SerialName("send") SEND,
    /** A WebSocket connection or URLConnection being opened. */
    @SerialName("connect") CONNECT,
}

@Serializable
data class StackFrame(
    val className: String,
    val method: String,
    val file: String? = null,
    val line: Int? = null,
    /** App code (true) or library/framework code (false). */
    val app: Boolean,
)

/** The stack at the moment app code issued the request (FR-009..012). */
@Serializable
data class Initiator(
    val thread: String,
    val site: InitiatorSite,
    val frames: List<StackFrame>? = null,
    /** Index into [frames] of the first app frame. */
    val firstAppFrame: Int? = null,
    /** Frames cut by the frame cap. */
    val truncatedFrames: Int? = null,
    /** Why there are no frames (FR-012); set iff [frames] is null. */
    val missing: String? = null,
    /** What the app was handling when it issued the call — a click, a back, an app scope (feature 016). */
    val cause: io.yamsergey.dta.protocol.timeline.CauseLink? = null,
) {
    init {
        require(frames != null || missing != null) { "Initiator without frames must state why (FR-012)" }
    }

    companion object {
        const val MAX_FRAMES = 64
    }
}

/** One captured unit of network activity; `type` is http | ws-connection | ws-message. */
@Serializable
sealed interface NetworkEntry {
    /** `<runId>:<seq>`. */
    val id: String
    val runId: String
    /** Start time: request start, connect, or message time. */
    val timeMs: Long
    /** okhttp3 | urlconnection | okhttp3-ws | nv-websocket | java-websocket */
    val library: String
    /** Null only on incoming WebSocket messages. */
    val initiator: Initiator?
    /** What each network script did to this entry (feature 005, protocol 4: one record per script that acted, in list order); empty when untouched. */
    val interventions: List<InterventionRecord>

    /** List form: everything but headers. */
    fun summary(): NetworkEntry
}

@Serializable
@SerialName("http")
data class HttpEntry(
    override val id: String,
    override val runId: String,
    override val timeMs: Long,
    override val library: String,
    override val initiator: Initiator? = null,
    val method: String,
    val url: String,
    val state: HttpState,
    val status: Int? = null,
    /** Exception class and message when [state] is failed. */
    val failure: String? = null,
    val durationMs: Long? = null,
    val requestHeaders: List<Header>? = null,
    val responseHeaders: List<Header>? = null,
    val requestBody: BodyInfo? = null,
    val responseBody: BodyInfo? = null,
    /** h2, http/1.1 when known. */
    val protocol: String? = null,
    override val interventions: List<InterventionRecord> = emptyList(),
    /** The request as the app built it, when the script changed it; the fields above are the wire view. */
    val appRequest: HttpRequestSnapshot? = null,
    /** The response as delivered to the app, when the script changed it. */
    val appResponse: HttpResponseSnapshot? = null,
) : NetworkEntry {
    override fun summary() = copy(
        requestHeaders = null,
        responseHeaders = null,
        appRequest = appRequest?.copy(headers = emptyList()),
        appResponse = appResponse?.copy(headers = emptyList()),
    )
}

@Serializable
@SerialName("ws-connection")
data class WsConnectionEntry(
    override val id: String,
    override val runId: String,
    override val timeMs: Long,
    override val library: String,
    override val initiator: Initiator? = null,
    val url: String,
    val state: WsState,
    val openedAtMs: Long? = null,
    val closedAtMs: Long? = null,
    val closeCode: Int? = null,
    val closeReason: String? = null,
    val failure: String? = null,
    val handshakeHeaders: List<Header>? = null,
    /** Sent + received. */
    val messageCount: Int = 0,
    override val interventions: List<InterventionRecord> = emptyList(),
    /** The handshake request as the app built it, when the script changed it ([url] is where it connected, as for [HttpEntry]). */
    val appRequest: HttpRequestSnapshot? = null,
) : NetworkEntry {
    override fun summary() = copy(handshakeHeaders = null, appRequest = appRequest?.copy(headers = emptyList()))
}

@Serializable
@SerialName("ws-message")
data class WsMessageEntry(
    override val id: String,
    override val runId: String,
    override val timeMs: Long,
    override val library: String,
    override val initiator: Initiator? = null,
    val connectionId: String,
    val direction: Direction,
    val opcode: MessageOpcode,
    /** What went on (or came off) the wire. */
    val payload: BodyInfo,
    override val interventions: List<InterventionRecord> = emptyList(),
    /** What the app sent or received, when the script changed it. */
    val appPayload: BodyInfo? = null,
    /** The connection's URL, so a message names its socket without the connection entry. */
    val url: String? = null,
    /** Pushed by DTA (feature 020): the server never sent it; [payload] is what the app received. */
    val injected: WsInjection? = null,
    /** Feature 039: what the message is (038 formats, or the app's own format rule), set by the daemon on text messages. */
    val envelope: Envelope? = null,
) : NetworkEntry {
    override fun summary() = this
}

// ---- feature 020: messages pushed to the app ---------------------------------------------

@Serializable
enum class InjectionSource {
    /** An agent or a person, through `network.ws.push`. */
    @SerialName("client") CLIENT,
    /** The network script (`push`, `conn.push`, a timer). */
    @SerialName("script") SCRIPT,
}

@Serializable
enum class InjectionDelivery {
    /** On the library's reading thread, where real messages arrive. */
    @SerialName("reading-thread") READING_THREAD,
    /** From DTA's thread: no frame arrived within the wait. */
    @SerialName("dta-thread") DTA_THREAD,
}

/** How a pushed message reached the app: never mistakable for a server message (FR-005). */
@Serializable
data class WsInjection(
    val by: InjectionSource,
    val scriptId: String? = null,
    /** Where in the script it was pushed; null for the script's top level. */
    val handler: ScriptHandler? = null,
    val delivery: InjectionDelivery,
    /** From the push (after any delay) to its delivery. */
    val waitedMs: Long,
)

/** Result of `network.ws.push`. */
@Serializable
data class WsPushResult(
    val entryId: String,
    val connectionId: String,
    val delivery: InjectionDelivery,
    val waitedMs: Long,
    /** The app's listener threw on the message (only seen when delivered from DTA's thread). */
    val listenerError: String? = null,
)

// ---- feature 012: a link that reached the app ------------------------------------------

/** How a link reached its activity. */
@Serializable
enum class LinkDelivery {
    /** The process started for it (the first activity of the process). */
    @SerialName("cold-start") COLD_START,
    /** A new activity was created for it in a running process. */
    @SerialName("created") CREATED,
    /** A running activity received it as a new intent. */
    @SerialName("new-intent") NEW_INTENT,
    /** The task was brought back from recents: the original intent again, not a new link. */
    @SerialName("from-recents") FROM_RECENTS,
}

/** One extra of the intent: its value as text, or why it was not read (feature 012 R2). */
@Serializable
data class IntentExtra(val key: String, val type: String? = null, val value: String? = null, val notRead: String? = null)

/**
 * An intent with a URI delivered to an activity of the app (feature 012): the first kind of the
 * app's history that is not network traffic; it shares the journal, runs, Clear and the archive.
 */
@Serializable
@SerialName("link")
data class LinkEntry(
    override val id: String,
    override val runId: String,
    override val timeMs: Long,
    val uri: String,
    val scheme: String? = null,
    val host: String? = null,
    val path: String? = null,
    val query: List<Header> = emptyList(),
    val action: String? = null,
    val categories: List<String> = emptyList(),
    /** Intent flags, hexadecimal. */
    val flags: String? = null,
    val extras: List<IntentExtra> = emptyList(),
    /** The receiving activity's class. */
    val activity: String,
    val delivery: LinkDelivery,
    /** Who sent it (Activity.getReferrer); null is unknown. */
    val referrer: String? = null,
) : NetworkEntry {
    override val library: String get() = "intent"
    override val initiator: Initiator? get() = null
    override val interventions: List<InterventionRecord> get() = emptyList()
    override fun summary() = this
}

/** What happened to a link the daemon opened (feature 012 US2). */
@Serializable
enum class LinkOpenOutcome {
    @SerialName("received") RECEIVED,
    @SerialName("other-app") OTHER_APP,
    @SerialName("chooser") CHOOSER,
    @SerialName("not-handled") NOT_HANDLED,
}

/** One host the app declares for App Links: the system's verification state and the user's choice. */
@Serializable
data class AppLinkHost(val host: String, val state: String, val reason: String? = null, val enabled: Boolean? = null)

/** `links.verification` (feature 012 US3); [reason] when the state is unavailable or there is none. */
@Serializable
data class AppLinksState(val available: Boolean, val hosts: List<AppLinkHost> = emptyList(), val linkHandlingAllowed: Boolean? = null, val reason: String? = null)

/** `links.open`: who received the link; [recordId] the link entry when the app recorded it. */
@Serializable
data class LinkOpenResult(
    val outcome: LinkOpenOutcome,
    val activity: String? = null,
    val packageName: String? = null,
    val recordId: String? = null,
    val reason: String? = null,
    /** For an http(s) link the app did not receive: its host's App Links state. */
    val appLinks: AppLinkHost? = null,
)

// ---- feature 005: intervention -------------------------------------------------------

@Serializable
enum class ScriptHandler {
    @SerialName("request") REQUEST,
    @SerialName("response") RESPONSE,
    @SerialName("ws-send") WS_SEND,
    @SerialName("ws-receive") WS_RECEIVE,
    /** A script timer (feature 020): log lines and pushes from `every`/`after`. */
    @SerialName("timer") TIMER,
}

@Serializable
enum class ChangedField {
    @SerialName("url") URL,
    @SerialName("method") METHOD,
    @SerialName("headers") HEADERS,
    @SerialName("body") BODY,
    @SerialName("status") STATUS,
    @SerialName("payload") PAYLOAD,
    /** Feature 006: the needle's UTF-8 bytes were found inside a binary body. */
    @SerialName("request-body-binary") REQUEST_BODY_BINARY,
    @SerialName("response-body-binary") RESPONSE_BODY_BINARY,
    @SerialName("payload-binary") PAYLOAD_BINARY,
    /** Feature 011: found in a field of the body as its protobuf schema decodes it; the page's `fields` name it. */
    @SerialName("request-body-decoded") REQUEST_BODY_DECODED,
    @SerialName("response-body-decoded") RESPONSE_BODY_DECODED,
    @SerialName("payload-decoded") PAYLOAD_DECODED,
}

/** What the network script did to one entry (FR-016): never a silent intervention. */
@Serializable
data class InterventionRecord(
    val scriptId: String,
    /** The script's name at the time (protocol 4). */
    val scriptName: String? = null,
    /** True when the script is a rule (origin `rule`): `script:rules` matches it. */
    val rule: Boolean = false,
    /** Handlers that ran and changed something or had an effect. */
    val handlers: List<ScriptHandler> = emptyList(),
    val changed: List<ChangedField> = emptyList(),
    /** Time spent in `sleep()`. */
    val delayMs: Long? = null,
    /** Time spent in the script, excluding `sleep()`. */
    val scriptMs: Long = 0,
    val throttleBytesPerSecond: Long? = null,
    /** Answered by the script: nothing went on the wire. */
    val mocked: Boolean = false,
    /** The app saw a failure (HTTP) or the message was not delivered (WebSocket). */
    val dropped: Boolean = false,
    /** The script cut the WebSocket connection the way a network failure does (`conn.close()`). */
    val closedConnection: Boolean = false,
    /** A handler error; the traffic passed unchanged. */
    val error: String? = null,
    /** What happened, in the script's own words (`description()`); handlers' words joined by "; ". */
    val description: String? = null,
)

@Serializable
data class HttpRequestSnapshot(
    val url: String,
    val method: String,
    val headers: List<Header>,
    val body: BodyInfo? = null,
)

@Serializable
data class HttpResponseSnapshot(
    val status: Int,
    val headers: List<Header>,
    val body: BodyInfo? = null,
)

@Serializable
enum class RunEnd {
    /** The process died without the run being closed; inferred at the next start. */
    @SerialName("process-ended") PROCESS_ENDED,
}

@Serializable
data class ProcessRun(
    /** `r<startEpochMs>-<pid>`. */
    val runId: String,
    val pid: Int,
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
    /** Null for the live run. */
    val ended: RunEnd? = null,
)

/** What a page was computed over (FR-022, FR-026, FR-029, FR-035). Always present. */
@Serializable
data class Coverage(
    val searched: Int,
    val stored: Int,
    val earliestMs: Long? = null,
    val evicted: Int = 0,
    val dropped: Int = 0,
    val persisted: Boolean,
    val runs: List<ProcessRun> = emptyList(),
    /**
     * D-439: how many requests, connections and messages of the current run are stored (links aside), counted by the app.
     * Given by the answers over the current run alone, so a screen's count of the run is not worked out from pages.
     */
    val runEntries: Int? = null,
    /** e.g. `binary bodies (12)`. */
    val notSearched: List<String>? = null,
    val clearedAtMs: Long? = null,
    /** Journal records on the device the host has not indexed yet (feature 011). */
    val hostLagRecords: Long? = null,
    /**
     * True while the app is still reading its earlier runs' journal after its start: the counts
     * (stored, earliest, runs) are not complete yet, and nothing new is in the journal until then.
     */
    val deviceReading: Boolean? = null,
    /** Finished bodies not yet copied to the host. */
    val bodiesPending: Int? = null,
    /** Bodies that will never be on the host (gone from the device before the copy). */
    val bodiesNotArchived: Int? = null,
    /** Closed epochs of this app outside the query's scope. */
    val archivedEpochs: Int? = null,
    /** Why archiving stopped (disk full, write failure); live history keeps working. */
    val archivingStopped: String? = null,
    /** Feature 066: journal and bodies on the device, in bytes. */
    val deviceBytes: Long? = null,
    /** The device's keep-on-device budget and warning size in force. */
    val keepBytes: Long? = null,
    val warnBytes: Long? = null,
    /** Why the device stays over its budget: `no-archive`, `stale-archive` or `unarchived`. */
    val trimHeld: String? = null,
    /** When the device last accepted an acknowledgement from a computer. */
    val lastArchivedMs: Long? = null,
    /** The journal position up to which the device may have removed what a computer archived (`segment:line`). */
    val archivedThrough: String? = null,
    /** Entries the device removed after a computer archived them, by that computer's id. */
    val archivedOnly: Map<String, Int>? = null,
    /** Entries the device removed after another computer archived them (they are not here). */
    val archivedByOther: Int? = null,
    /** Entries the device removed after an earlier DTA run of this computer archived them, whose history was not kept. */
    val archivedByEarlierRun: Int? = null,
    /** Entries kept on this computer only: the device removed them after archiving. */
    val hostOnly: Long? = null,
    /** Why this computer does not let the device trim: `copy-behind`, `archive-stopped`. */
    val archiveHeld: String? = null,
)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class RedactionInfo(
    /** Always on the wire (D-041): a JSON reader sees `applied: true`, not only a missing field. */
    @kotlinx.serialization.EncodeDefault val applied: Boolean = true,
    /**
     * 072: true on an answer to an agent (cli, mcp): the daemon's setting "agents see redacted data" decided it, so
     * `applied = false` with this says the setting is off in the plugin's settings.
     */
    val forAgents: Boolean = false,
    /** Locations masked, each with the fingerprint and length its mask shows (072 FR-009). */
    val masked: List<MaskedLocation> = emptyList(),
    /** Bodies/payloads not returned because they could not be redacted. */
    val withheld: List<String> = emptyList(),
)

/** 072: one masked place: where (e.g. `entry r..:4 request.header Authorization`), the credential's fingerprint (12 hex) and its length in characters. */
@Serializable
data class MaskedLocation(
    val place: String,
    /** Null for a value a body's preview cuts off: the fingerprint of its prefix would equal no fingerprint of the value (072 edge). */
    val fingerprint: String?,
    /** Null for a cut-off value: the length of its prefix is not the value's. */
    val length: Int?,
    /** A JWT's readable parts, and the fingerprints of the rest (072 FR-008). */
    val jwt: JwtParts? = null,
)

@Serializable
enum class MatchLocation {
    @SerialName("url") URL,
    @SerialName("request-body") REQUEST_BODY,
    @SerialName("response-body") RESPONSE_BODY,
    @SerialName("payload") PAYLOAD,
    /** Feature 006: the needle's UTF-8 bytes were found inside a binary body. */
    @SerialName("request-body-binary") REQUEST_BODY_BINARY,
    @SerialName("response-body-binary") RESPONSE_BODY_BINARY,
    @SerialName("payload-binary") PAYLOAD_BINARY,
    /** Feature 011: found in a field of the body as its protobuf schema decodes it; the page's `fields` name it. */
    @SerialName("request-body-decoded") REQUEST_BODY_DECODED,
    @SerialName("response-body-decoded") RESPONSE_BODY_DECODED,
    @SerialName("payload-decoded") PAYLOAD_DECODED,
}

/** Feature 071: one process run as an answer's scope names it, with its kept count. */
@Serializable
data class ScopeRun(
    val runId: String,
    val entries: Long,
    val startedMs: Long? = null,
    val endedMs: Long? = null,
    /** Set when the run has ended (the app's process stopped). */
    val ended: RunEnd? = null,
)

/** Feature 071: an archived epoch as an answer's scope names it. */
@Serializable
data class ScopeEpoch(val id: String, val entries: Long, val closedMs: Long? = null, val reason: EpochCloseReason? = null)

/**
 * Feature 071 (FR-004, FR-014): what an answer covered. With the switch off it is the app's current run,
 * and [outside] says how much this computer keeps besides it; with it on, the whole history.
 */
@Serializable
data class HistoryScope(
    /** The archive switch as answered. */
    val archive: Boolean,
    /** Entries in the scope, from kept counters (the caption's M). */
    val entries: Long,
    /** The app's current run (the last one received when the app is gone); null when none was received. */
    val run: ScopeRun? = null,
    /** The run before the current one in the live history (the restart banner names it); null when none. */
    val previous: ScopeRun? = null,
    /** Entries kept on this computer outside the scope (earlier runs, archived epochs); null when none. */
    val outside: Long? = null,
    /** With the switch on: the live history's runs, newest first. */
    val runs: List<ScopeRun>? = null,
    /** With the switch on: the archived epochs, newest first. */
    val epochs: List<ScopeEpoch>? = null,
    /** An explicit archived scope answered instead (`archiveScope`), as given. */
    val explicit: String? = null,
    /** `run:all` was in the query while the switch was off: it widened nothing. */
    val runAllIgnored: Boolean = false,
    /** D-079 (FR-004): the app's journal was not read yet, so its current run is not known (a fresh daemon's first answer). */
    val runNotKnownYet: Boolean = false,
    /** The app is not running and this computer had read none of its current history: what it recorded on the device is not in this answer. */
    val deviceNotRead: Boolean = false,
    /** With [deviceNotRead], when the answer is this computer's copy of the app's history: that, in words, with what was not read. */
    val notRead: String? = null,
    /** A search only (a list says it in its coverage): journal records of the device not read yet when it started. */
    val hostLagRecords: Long? = null,
)

/** Result of `network_list`. */
@Serializable
data class NetworkPage(
    val entries: List<NetworkEntry>,
    val matches: Map<String, List<MatchLocation>>? = null,
    /** Cursor for the next page when more entries match after this one (feature 069: matches are not counted). */
    val next: String? = null,
    val coverage: Coverage,
    val redaction: RedactionInfo? = null,
    val degraded: List<DegradationMarker>? = null,
    /** Entries of the page that come from the archive, by id (feature 011). */
    val archived: Map<String, ArchivedMark>? = null,
    /** Decoded protobuf fields where a body search matched, by entry id, e.g. `items[0].name` (feature 011). */
    val fields: Map<String, List<String>>? = null,
    /** Feature 040: the page's rows that hold every search word of the query line, and where. */
    val hits: Map<String, List<SearchHit>>? = null,
    /** Feature 043: the saved filters behind this page. */
    val saved: SavedFiltersApplied? = null,
    /** Feature 071: what the page covered. */
    val scope: HistoryScope? = null,
)

/** One entry's search hits (feature 040). */
@Serializable
data class EntryHits(val id: String, val timeMs: Long, val hits: List<SearchHit>)

/** Result of `network_search` (feature 040): the entries with hits, in list order, paged. */
@Serializable
data class SearchPage(
    val entries: List<EntryHits>,
    /** Cursor for the next page when more entries have hits (feature 069: they are not counted). */
    val next: String? = null,
    /** What this page's search could not read, for the entries it read. */
    val notSearched: List<String>? = null,
    val degraded: List<DegradationMarker>? = null,
    /** Feature 043: the saved filters behind this page. */
    val saved: SavedFiltersApplied? = null,
    /** Feature 071: what the search covered. */
    val scope: HistoryScope? = null,
    /** D-041: what redaction masked or withheld in the rows (a streamed search's final statement). */
    val redaction: RedactionInfo? = null,
)

/** Result of `network_entry`. */
@Serializable
data class NetworkEntryDetail(
    val entry: NetworkEntry,
    /** ws-connection only, chronological, summary form. */
    val messages: List<WsMessageEntry>? = null,
    /** Messages beyond [MAX_MESSAGES] not included. */
    val messagesTruncated: Int? = null,
    /** Messages before the first one listed that are not included: set when a window was asked for ([messagesTruncated] counts the ones after it). */
    val messagesBefore: Int? = null,
    val redaction: RedactionInfo? = null,
    val degraded: List<DegradationMarker>? = null,
    /** Set when the entry comes from the archive (feature 011). */
    val archived: ArchivedMark? = null,
    /** Feature 041: ws-connection only — how the app's format rules for its URL read its messages (the daemon's). */
    val formatUse: List<FormatUse>? = null,
    /** An entry answered from the copy of a stopped or paused app that may hold less than the device (a socket's messages): in words. */
    val notRead: String? = null,
) {
    companion object {
        const val MAX_MESSAGES = 1000
    }
}

/** JSON part of `network_body`; the wire bytes follow as binary frames. */
@Serializable
data class NetworkBodyResult(val body: BodyInfo)

/** Result of `network.export` (feature 026): what the HAR file holds. */
@Serializable
data class NetworkExportResult(
    val file: String,
    /** HTTP exchanges and WebSocket connections written. */
    val entries: Int,
    val webSocketMessages: Int,
    /** Bodies and payloads written. */
    val bodies: Int,
    /** Bodies left out (not stored, withheld by redaction, unreadable); each says why in the file. */
    val bodiesOmitted: Int,
    /** Messages beyond what a connection's details carry, not in the file. */
    val messagesNotExported: Int = 0,
    /** Records the device holds that this computer had not read when the app stopped answering: not in the file. */
    val recordsNotRead: Long? = null,
    /** Feature 043: the saved filters behind what was written. */
    val saved: SavedFiltersApplied? = null,
    /** Feature 071 (FR-004): the scope the list answered, what lies outside it included. */
    val scope: HistoryScope? = null,
    /** Feature 072 (FR-004): what redaction masked in the file (the places the file holds); null when it was not asked. */
    val redaction: RedactionInfo? = null,
    /** 077 A1: of the file written. */
    val sizeBytes: Long = 0,
    val sha256: String? = null,
)

/** Result of `network_clear`. */
@Serializable
data class ClearResult(
    val clearedEntries: Int,
    val clearedAtMs: Long,
    /** Feature 066: what was not on this computer yet and is gone (the copy before the clear did not finish). */
    val notKept: NotKept? = null,
)

@Serializable
enum class EntryChange {
    @SerialName("created") CREATED,
    @SerialName("updated") UPDATED,
}

/** Data of the `network.entry` event. */
@Serializable
data class NetworkEntryEvent(
    val entry: NetworkEntry,
    val change: EntryChange,
    /** Feature 068: entries this watcher missed before this one (it fell behind); null when none. */
    val missed: Int? = null,
) {
    companion object {
        const val NAME = "network.entry"
        const val DROPPED = "network.events-dropped"
    }
}

/**
 * Per-library capture status in the `network` capability. A library is captured through several
 * events (feature 019): [notCaptured] names those that are not (degraded or unavailable),
 * [captured] those that are when only some are (degraded). [reason] is plain text: what is not
 * captured, why, and what to do; [detail] keeps the raw causes (runtime codes) for diagnosis.
 */
@Serializable
data class LibraryStatus(
    val name: String,
    val status: CapabilityStatus.Status,
    val reason: String? = null,
    val notCaptured: List<String>? = null,
    val captured: List<String>? = null,
    val detail: String? = null,
)

/** Storage bounds stated by the `network` capability; null is no limit (the default). */
@Serializable
data class NetworkBounds(val historyBytes: Long? = null, val bodyBytes: Long? = null)

object NetworkLibraries {
    const val OKHTTP3 = "okhttp3"
    const val URLCONNECTION = "urlconnection"
    const val OKHTTP3_WS = "okhttp3-ws"
    const val NV_WEBSOCKET = "nv-websocket"
    const val JAVA_WEBSOCKET = "java-websocket"
    /** Detected only: its traffic bypasses the captured HTTP stack (feature 006). */
    const val GRPC = "grpc"
    /** Detected with its engines (feature 030): OkHttp and Android engines are captured through those stacks; CIO and Java are not. */
    const val KTOR = "ktor-client"

    /** Feature 060: read over DevTools by the daemon when the app's browser capture is on. */
    const val WEBVIEW = io.yamsergey.dta.protocol.web.Web.WEBVIEW
    const val CUSTOM_TAB = io.yamsergey.dta.protocol.web.Web.CUSTOM_TAB

    val ALL = listOf(OKHTTP3, URLCONNECTION, OKHTTP3_WS, NV_WEBSOCKET, JAVA_WEBSOCKET, GRPC, KTOR)
}
