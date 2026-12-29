package io.yamsergey.dta.protocol.ops

import io.yamsergey.dta.protocol.answers.AnswerForm
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The ONE list of what DTA can do (feature 008, research R6). The daemon's
 * dispatcher, the `dta` CLI commands and the `dta mcp` tools are all derived
 * from it, so the three cannot drift (constitution VI, FR-022/023).
 */
enum class ParamType { STRING, INT, LONG, BOOLEAN, ENUM, STRING_LIST, ENUM_LIST, STRING_MAP }

/** How the device and app of an operation are chosen (FR-010). */
enum class Scope {
    /** Neither. */
    NONE,

    /** A device; a single connected one is chosen when omitted. */
    DEVICE,

    /** A device and an app with DTA inside; the foreground app is chosen when omitted. */
    APP,

    /** Layout: like [APP], but without DTA in the app the system fallback captures the screen. */
    APP_OR_FALLBACK,
}

data class ParamSpec(
    val name: String,
    val type: ParamType,
    val description: String,
    val required: Boolean = false,
    val enumValues: List<String> = emptyList(),
    /** The CLI takes it as a positional argument instead of an option. */
    val positional: Boolean = false,
    /** A path on this machine: the CLI makes it absolute before sending (the daemon's cwd differs). */
    val path: Boolean = false,
    /** Short CLI alias (`-o`). */
    val cliShort: String? = null,
    /** The CLI option's name instead of the one derived from [name] (`--screen` for `screenOutput`). */
    val cliName: String? = null,
    /** Not on the command line: its value would not print (an inline image). Agents and the plugin still get it. */
    val cliHidden: Boolean = false,
    /** The CLI takes the rest of the line as this value, words starting with - included (`-host:x status:2xx`). */
    val cliWords: Boolean = false,
)

data class OperationSpec(
    val name: String,
    val description: String,
    val scope: Scope,
    val params: List<ParamSpec> = emptyList(),
    /** Streams events until cancelled (CLI only). */
    val streaming: Boolean = false,
    /** Not offered to agents. */
    val cliOnly: Boolean = false,
    private val cliPathOverride: List<String>? = null,
    /** Appended to the description agents read (what only an agent can use, e.g. an MCP resource). */
    private val agentNote: String? = null,
) {
    val toolName: String get() = name.replace('.', '_')

    /** This operation with its description and its params' descriptions passed through [f]. */
    internal fun mapTexts(f: (String) -> String): OperationSpec =
        copy(description = f(description), params = params.map { it.copy(description = f(it.description)) })

    /** As agents read it: [agentNote] appended. */
    internal fun forAgents(): OperationSpec = if (agentNote == null) this else copy(description = "$description $agentNote", agentNote = null)
    val cliPath: List<String> get() = cliPathOverride ?: name.split('.')

    fun param(name: String): ParamSpec? = params.firstOrNull { it.name == name }

    /** JSON Schema of the tool input: the params plus `device`/`app` per [scope]. */
    fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            if (scope != Scope.NONE) {
                putJsonObject("device") {
                    put("type", "string")
                    put("description", "Device serial. Omit when one device is connected.")
                }
            }
            if (scope == Scope.APP || scope == Scope.APP_OR_FALLBACK) {
                putJsonObject("app") {
                    put("type", "string")
                    put("description", "Package name. Omit to use the foreground app.")
                }
            }
            params.forEach { p -> put(p.name, p.schema()) }
        }
        val required = params.filter { it.required }
        if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(it.name) } }
        put("additionalProperties", false)
    }

    private fun ParamSpec.schema(): JsonObject = buildJsonObject {
        when (type) {
            ParamType.STRING -> put("type", "string")
            ParamType.INT, ParamType.LONG -> put("type", "integer")
            ParamType.BOOLEAN -> put("type", "boolean")
            ParamType.ENUM -> {
                put("type", "string")
                putJsonArray("enum") { enumValues.forEach { add(it) } }
            }
            ParamType.STRING_LIST -> {
                put("type", "array")
                putJsonObject("items") { put("type", "string") }
            }
            ParamType.ENUM_LIST -> {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "string")
                    putJsonArray("enum") { enumValues.forEach { add(it) } }
                }
            }
            ParamType.STRING_MAP -> {
                put("type", "object")
                putJsonObject("additionalProperties") { put("type", "string") }
            }
        }
        put("description", description)
    }
}

@Serializable
enum class DeviceRule {
    @SerialName("named") NAMED,
    @SerialName("only-device") ONLY_DEVICE,
}

@Serializable
enum class AppRule {
    @SerialName("named") NAMED,
    @SerialName("foreground") FOREGROUND,
}

/** How the device and app of a result were chosen (data-model). Present whenever either was involved. */
@Serializable
data class SelectionStatement(
    val device: String,
    val deviceRule: DeviceRule,
    val app: String? = null,
    val appRule: AppRule? = null,
    val note: String? = null,
)

/** Envelope of every operation result, identical in CLI `--json` and MCP output. */
@Serializable
data class Selected(
    val selection: SelectionStatement? = null,
    val result: JsonElement,
)

/** Error codes of the client interface (contract daemon-protocol). */
object ClientErrorCodes {
    const val NO_DEVICE = -32010
    const val SEVERAL_DEVICES = -32011
    const val NO_APP = -32012
    const val NOT_FOUND = -32013
    const val NOT_AVAILABLE = -32014
    /** 070: the answer was abandoned for a newer query of the same view; nobody waits for it. */
    const val SUPERSEDED = -32015
    /** Feature 071: the client cancelled the call (`request.cancel`). */
    const val CANCELLED = -32016
    /** 081: a field of [NOT_AVAILABLE]'s details, true when a stopped app's recorded history was not read and nothing else could answer. */
    const val HISTORY_NOT_READ = "historyNotRead"
    /** 081: a field of [NOT_AVAILABLE]'s details, true when the app is there and did not answer (it may be stalled). */
    const val APP_STALLED = "appStalled"
}

private val STORE = ParamSpec("store", ParamType.STRING, "The store as data.list shows it: db:<file>, prefs:<name>, datastore:<file>.", required = true, positional = true)
private val PASSPHRASE = ParamSpec("passphrase", ParamType.STRING, "SQLCipher passphrase, only for an encrypted database the app has not opened.")

object Catalog {
    /** Feature 040: the query line, shared by network.list and network.search. */
    private val QUERY_LINE_HELP =
        "Query line: key:value words filter — any entry: body: (text in any body, case ignored; body:/regex/ a pattern, also req:/…/ resp:/…/ — slashes group spaces, case ignored unless (?-i), body:\"/x/\" stays literal), url:, host:, kind:, source:app|webview|custom-tab, has:intervention, script:<id> (entries that script changed), script:rules (entries any rule changed), run:, since:5m, until:; " +
        "HTTP: method:, status: (200, 4xx, failed, pending, error = 4xx, 5xx or failed), header:name or header:name=text, req: / resp: (text in the request or response body), mime:json, duration:>1s, size:>100k; " +
        "WebSocket: dir:sent|received, frame:text|binary, type: and topic: (as the message format reads them), conn:<connection id>, status:open|closed|connecting|failed|1006, header: (handshake), size:; " +
        "redacted:#fingerprint (12 hex, as a mask shows it: [redacted len=N #fingerprint]) the entries where that value is masked — masked places only, in any app run; " +
        "bare GET/POST… and http/ws too; -key:value leaves matches out); other words and \"quoted phrases\" are searched exactly " +
        "(case and separators ignored: orderId = order_id = order id) in URLs, headers, bodies and message payloads; typos:on (or typos) also allows one typo in words of 5+ letters (numbers stay exact; body: is always exact). " +
        "Answers cover the app's current run unless archive is on (run:all alone widens nothing; run:current narrows a whole-history answer). No time limit cuts a pattern or a search."

    /** Feature 072 (FR-004): what an agent reads in every description whose answer is redacted. */
    private const val REDACTION_NOTE = "Secrets are masked while redaction for agents is on (the default; the answer's redaction says): [redacted len=N #fingerprint] — equal fingerprints are equal values wherever they occur; find the entries holding one with the query term redacted:#fingerprint."

    /** Feature 072: the operations whose answers (and, for the watches, events) are redacted for agents. */
    private val REDACTED_FOR_AGENTS = setOf(
        "network.list", "network.search", "network.entry", "network.body", "network.export", "network.watch", "links.list", "links.entry",
        "timeline.events", "timeline.watch", "timeline.causes", "timeline.sequence", "state.current", "state.graph", "state.path",
        "network.script.set", "network.script.list", "network.script.status", "network.script.enable", "network.script.logs",
    )

    /** Feature 077 (FR-027): what an agent reads in every description whose answer shows the app's own values. */
    private const val APP_VALUES_NOTE = "The app's values (state, arguments, extras, preferences, rows, text files) are masked while redaction for agents is on (the default; the answer's redaction says): [redacted len=N #fingerprint]; names, keys, types, ids and counts stay readable, and a binary file is not given. Writes by id take your values as you give them."

    /** Feature 077: the operations whose answers show the app's values and are masked for agents. */
    private val APP_VALUES_REDACTED = setOf(
        "runtime.viewmodels", "runtime.viewmodel", "runtime.navigation", "runtime.activities", "runtime.heap.fields",
        "data.prefs.read", "data.db.query", "data.files.read", "data.proto.read",
    )

    /** Decision 2026-11-22: typo tolerance is asked for, never the default. */
    private val TYPOS = ParamSpec("typos", ParamType.BOOLEAN, "Search words and phrases also match one typo away, in words of 5+ letters (as typos:on in q); off by default: exact, case and separators ignored. body: text is always exact.")

    /** Feature 067: a live view's name. 069 R13: no match sets are reused; 070: only a different query supersedes. */
    private val VIEW = ParamSpec(
        "view", ParamType.STRING,
        "A live view's name, chosen by the client (one per list it keeps up to date; omit it for one-off calls). " +
            "A different query of the same view supersedes that view's running pass: the older call ends with a SUPERSEDED error and its answer is dropped. " +
            "The same query again (its next page, a relist) does not supersede it.",
        cliHidden = true,
    )

    /** Feature 071: the archive switch; off, answers cover the app's current run. */
    private val ARCHIVE = ParamSpec(
        "archive", ParamType.BOOLEAN,
        "Include the archive: every earlier run and archived history this computer keeps for the app, newest first, archived entries marked with their epoch. " +
            "Without it, only the app's current run (since its process last started); the answer's scope says how much more is kept.",
    )

    /** Feature 071: `runs` narrows within the scope; it never widens it (the switch does). */
    private val RUNS = ParamSpec("runs", ParamType.ENUM, "current: only the app's current run; all: every run. Without archive the answer covers the current run either way.", enumValues = listOf("current", "all"))

    /** Feature 011's explicit archived scopes (was `archive`); wins over the switch. */
    private val ARCHIVE_SCOPE = ParamSpec(
        "archiveScope", ParamType.STRING,
        "One archived part instead: all (every archived epoch), version:<name>, <fromMs>..<toMs>, or an epoch id from archive.list. Entries come marked with their epoch.",
    )

    private val NETWORK_FILTERS = listOf(
        ParamSpec("url", ParamType.STRING, "Case-insensitive URL substring; WebSocket messages match by their connection's URL."),
        ParamSpec("method", ParamType.STRING, "HTTP method, case-insensitive."),
        ParamSpec("status", ParamType.STRING, "Exact code (200), class (4xx), failed, pending, or error (4xx, 5xx or failed: a socket, failed or closed 1006)."),
        ParamSpec("kinds", ParamType.ENUM_LIST, "Entry kinds to include.", enumValues = listOf("http", "ws-connection", "ws-message")),
        ParamSpec("intervened", ParamType.BOOLEAN, "true: only entries a network script touched; false: only untouched ones."),
        ParamSpec("scriptId", ParamType.STRING, "Only entries this network script changed (its id, as network.script.list gives it; a prefix is enough), or rules for entries any rule changed. With run:current in q: this run's."),
    )

    /** Feature 065: the timeline takes Network's opt-out; its saved filters hide network rows only. */
    private val TIMELINE_IGNORE_SAVED = ParamSpec(
        "ignoreSavedFilters", ParamType.BOOLEAN,
        "Do not apply the app's saved network filters (they stay saved). By default they hide the network rows Network hides (requests, responses, sockets; never taps, screens or app events), and the result says how many.",
        cliName = "no-saved-filters",
    )

    private val TIMELINE_SOURCES = ParamSpec(
        "sources", ParamType.STRING_LIST,
        "Sources to include: input, ui, screen, network, nav, app (gaps and process ends always come).",
    )

    private val TIMELINE_KINDS = ParamSpec(
        "kinds", ParamType.STRING_LIST, "Kinds to include, e.g. ui/toast, network/request, input/click, input/touch, app/cart.removed. Naming kinds without timeline/gap leaves pause gaps out (UI comparison backed off); they are counted in gapsOmitted. Gaps that mean lost data always come.",
    )

    private val STATE_FACETS = ParamSpec(
        "facets", ParamType.STRING_LIST,
        "Facets that make a state, e.g. app.cart,nav.destination. Default: every available facet except nav.args and ui.windows.",
    )

    private val PART = ParamSpec(
        "part", ParamType.ENUM,
        "Which body. request, response, message: the wire side (the request as sent, the response as the server sent it). " +
            "app-request: the request as the app built it; app-response: the response as the app received it; app-message: the message as the app sent or received it — they differ only where the network script changed it. " +
            "A mocked entry has no wire side: request and response hold the app's request and the scripted answer. Default response (message for WebSocket messages).",
        enumValues = listOf("request", "response", "message", "app-request", "app-response", "app-message"),
    )

    /** 077 (the answers contract "Shared parameters"): concise or detailed, by the connection's kind unless the call says. */
    private val FORM = ParamSpec(
        "form", ParamType.ENUM,
        "concise (default over MCP): an overview with an id for every part not shown, to open one by id; detailed (default for the command line and the plugin): everything. An opened part is always detailed.",
        enumValues = AnswerForm.ALL,
    )

    private val FIELDS = ParamSpec("fields", ParamType.STRING_LIST, "Only these fields of every item in the list.")

    private val OUTPUT = ParamSpec(
        "output", ParamType.STRING,
        "Write the whole answer to this file (JSON Lines: a header line, then one item per line) and return its path, size, sha256 and item count. Without a path the file goes under the DTA home, answers/.",
        path = true, cliShort = "-o",
    )

    /** FR-004: tree or nested values read as an overview, parts opened by id. FR-006: answers that can be long take a file target. FR-008: both offer the two forms. */
    private val WITH_FORM = setOf("layout.tree", "runtime.viewmodels", "runtime.heap.fields", "runtime.heap.instances", "runtime.di")
    private val WITH_OUTPUT = setOf(
        "timeline.events", "timeline.sequence", "network.list", "network.search", "layout.tree", "runtime.viewmodels",
        "runtime.heap.instances", "runtime.di", "data.db.query", "data.files.read", "network.script.logs",
        // FR-011 (G1): the other operations whose answer is a list that can outgrow the overview: they too can write the whole answer to a file.
        "links.list", "timeline.causes", "state.graph", "state.path", "data.list", "data.db.schema", "data.prefs.read", "data.proto.read",
        "data.files.list", "runtime.threads", "runtime.functions", "runtime.activities", "runtime.navigation", "runtime.heap.compare", "network.entry", "runtime.viewmodel",
    )
    private val WITH_FIELDS = setOf(
        "timeline.events", "timeline.sequence", "network.list", "network.search", "runtime.viewmodels", "runtime.heap.instances",
        "runtime.di", "data.db.query", "network.script.logs",
    )

    /** [op] with the shared params it takes; one an op already has (data.files.read's output) is not added twice. */
    private fun withSharedParams(op: OperationSpec): OperationSpec {
        val shared = buildList {
            if (op.name in WITH_FORM || op.name in WITH_OUTPUT) add(FORM)
            if (op.name in WITH_FIELDS) add(FIELDS)
            if (op.name in WITH_OUTPUT) add(OUTPUT)
        }.filter { p -> op.param(p.name) == null }
        return if (shared.isEmpty()) op else op.copy(params = op.params + shared)
    }

    val all: List<OperationSpec> = listOf(
        OperationSpec(
            "devices.list", "List connected Android devices with their state (online, offline, unauthorized).",
            Scope.NONE, cliPathOverride = listOf("devices"),
        ),
        OperationSpec(
            "apps.list", "List apps on the device that have DTA inside and are running or paused by Android in the background (state), and which app is in the foreground.",
            Scope.DEVICE, cliPathOverride = listOf("apps"),
        ),
        OperationSpec(
            "apps.watch",
            "Follow apps with DTA connecting, losing their link, being refused, paused by Android in the background, resumed or ending, until interrupted. Every device when none is given; the app option narrows it to one app.",
            Scope.DEVICE, streaming = true, cliOnly = true, cliPathOverride = listOf("apps", "watch"),
        ),
        OperationSpec(
            "capability.report", "What DTA can see in the app: layout, network and script capabilities and each network library, with the reason when unavailable.",
            Scope.APP, cliPathOverride = listOf("capability"),
        ),
        OperationSpec(
            "layout.tree",
            "Capture the screen as a tree of windows and nodes (Views and Compose in one tree). Without DTA in the app the system fallback captures it and the result says so. Filters return matching nodes with their ancestors. " +
                "Form concise (the default over MCP) answers an overview of the first levels (every node with childCount and subtreeSize); detailed (the default of the command line's --json and the plugin) the whole tree. What an overview leaves out is listed under omitted with the node id to open it with (node). Call chains come as deltas: a node's callChain holds the frames added since its nearest ancestor with a chain (chainBase: the full chain; empty: same as the ancestor's; chainKeep: frames kept from the ancestor's first).",
            Scope.APP_OR_FALLBACK,
            listOf(
                ParamSpec("detail", ParamType.ENUM, "Compose detail: semantic (default), layout (adds containers) or composition (adds call chains).", enumValues = listOf("semantic", "layout", "composition")),
                ParamSpec("frameworkFrames", ParamType.BOOLEAN, "Include framework composables in call chains (composition detail)."),
                ParamSpec("framePackages", ParamType.STRING_LIST, "Keep only call-chain frames from these packages (a package or one below it); chains say they are filtered. With it, frameworkFrames does not matter. Also applies when opening a node."),
                ParamSpec("node", ParamType.LONG, "Open this node's subtree from your last capture of the app (an id from an earlier layout answer, listed under omitted); no new capture is taken."),
                ParamSpec("depth", ParamType.INT, "Levels below the roots (or below node) to return. Without it an overview shows as many levels as fit, and an opening three."),
                ParamSpec("text", ParamType.STRING, "Match nodes whose text, content description or hint contains this (case-insensitive)."),
                ParamSpec("type", ParamType.STRING, "Match by simple class name (View) or composable name (Compose)."),
                ParamSpec("resourceId", ParamType.STRING, "Match by full resource id (android:id/content)."),
                ParamSpec("rootId", ParamType.LONG, "Only search the subtree of this node id."),
                ParamSpec("screen", ParamType.BOOLEAN, "Also take the screen image and the windows on screen, with statements when the picture may not match the tree (secure window, lock screen, a change during the capture).", cliHidden = true),
                ParamSpec("screenOutput", ParamType.STRING, "Also take the screen and the windows on screen, writing the image (PNG) to this file; the result gives path, size and sha256.", path = true, cliName = "screen"),
            ),
            cliPathOverride = listOf("layout"),
        ),
        OperationSpec(
            "layout.watch",
            "Follow the app's screen changes as they happen (View layout passes, windows added or removed, Compose state), until interrupted. Nothing is recorded; the app watches only while this runs.",
            Scope.APP, streaming = true, cliOnly = true,
        ),
        OperationSpec(
            "layout.selection",
            "The layout elements the developer selected in the plugin's Layout tab (or an agent selected), shared by every client: read it when the developer says \"this\", \"the selected\", \"that button\". " +
                "Each element as it was when selected (kind, name, text, bounds, ids, call site, path from the window root, capture time and screen) and whether it is still on the latest captured screen (now: on-screen, gone, not-checked). " +
                "The selection is cleared when the app process ends (note says so).",
            Scope.APP,
            listOf(ParamSpec("fresh", ParamType.BOOLEAN, "Take a new capture first, so on-screen / gone is checked against the screen now.")),
        ),
        OperationSpec(
            "layout.select",
            "Select layout elements so the developer sees which ones you mean: the plugin's Layout tab selects and reveals them (nothing is drawn in the app). " +
                "By node ids from a layout capture, or by a screen point (px); mode set (default) replaces the selection, add / remove change it, clear empties it. " +
                "Ids and points are resolved against the latest capture of the app (one is taken when there is none); nothing matching is an error naming why.",
            Scope.APP,
            listOf(
                ParamSpec("mode", ParamType.ENUM, "set (default), add, remove or clear.", enumValues = listOf("set", "add", "remove", "clear")),
                ParamSpec("ids", ParamType.STRING_LIST, "Node ids from a layout capture.", cliName = "id"),
                ParamSpec("at", ParamType.STRING, "A screen point in px, \"x,y\": the innermost node there."),
                ParamSpec("elements", ParamType.STRING, "The plugin's own elements as JSON (SelectedElement list).", cliHidden = true),
            ),
        ),
        OperationSpec(
            "network.list",
            "List captured network traffic: HTTP exchanges, WebSocket connections and messages in one chronological list, with filters. Use sinceMs to fetch only what happened after a point in time.",
            Scope.APP,
            NETWORK_FILTERS + listOf(
                ParamSpec("sinceMs", ParamType.LONG, "Only entries at or after this epoch millisecond."),
                ParamSpec("untilMs", ParamType.LONG, "Only entries at or before this epoch millisecond."),
                ParamSpec("bodyContains", ParamType.STRING, "Text inside a body or payload, case ignored (as body: in q); a protobuf body decoded by a schema is searched in its fields, another binary body for the exact bytes."),
                RUNS,
                ParamSpec("limit", ParamType.INT, "Page size, 1..1000 (default 100)."),
                ParamSpec("order", ParamType.ENUM, "newest-first (default) or oldest-first.", enumValues = listOf("newest-first", "oldest-first")),
                ParamSpec("before", ParamType.STRING, "Cursor: the next value of a previous page."),
                ARCHIVE,
                ARCHIVE_SCOPE,
                ParamSpec("q", ParamType.STRING, "$QUERY_LINE_HELP Search words leave only the entries holding every word; the page's hits say where.", cliShort = "-q", cliName = "query"),
                ParamSpec("allRows", ParamType.BOOLEAN, "With search words: list every entry the filters keep, hits marked, instead of only the matches.", cliName = "all-rows"),
                TYPOS,
                ParamSpec("ignoreSavedFilters", ParamType.BOOLEAN, "Do not apply the app's saved filters to this call (they stay saved); by default they apply and the result names them.", cliName = "no-saved-filters"),
                VIEW,
            ),
        ),
        OperationSpec(
            "network.search",
            "Find where words occur in captured traffic: the entries holding every search word of the query, in list order, each with its hits — the place (url, request/response header, request/response body, payload, envelope), the matched span and a short excerpt. Use it to find where a value appeared without reading every body. " +
                "It covers the app's current run unless archive is on. It streams: the CLI prints entries as they are found (Ctrl-C stops it), an agent gets progress and the answer when limit entries are found, the scope is read, or it cancels; state says which (done, limit, stopped).",
            Scope.APP,
            listOf(
                ParamSpec("q", ParamType.STRING, "$QUERY_LINE_HELP At least one search word is needed.", required = true, positional = true),
                ParamSpec("limit", ParamType.INT, "Entries per page, 1..1000 (default 100)."),
                ParamSpec("order", ParamType.ENUM, "newest-first (default) or oldest-first.", enumValues = listOf("newest-first", "oldest-first")),
                ParamSpec("before", ParamType.STRING, "Cursor: the next value of a previous page."),
                ARCHIVE,
                ARCHIVE_SCOPE,
                TYPOS,
                ParamSpec("ignoreSavedFilters", ParamType.BOOLEAN, "Do not apply the app's saved filters to this call (they stay saved); by default they apply and the result names them.", cliName = "no-saved-filters"),
                VIEW,
            ),
        ),
        OperationSpec(
            "network.entry",
            "One entry in full: request and response headers, timing, initiator stack, body summaries; for a WebSocket connection its messages. " +
                "An entry a network script touched carries interventions, one record per script that acted, in list order (scriptId, scriptName, handlers, changed fields, delayMs, throttleBytesPerSecond, mocked, dropped, error, and the script's description) and the app's side of what changed in appRequest / appResponse (appPayload for a message).",
            Scope.APP,
            listOf(
                ParamSpec("id", ParamType.STRING, "Entry id from network.list.", required = true, positional = true),
                ParamSpec("part", ParamType.STRING, "A header value the entry showed as a window (requestHeaders/<n> or responseHeaders/<n>, from its part): read that value on from offset."),
                ParamSpec("offset", ParamType.INT, "With part: the first character of the window (default 0)."),
                ParamSpec("limit", ParamType.INT, "With part: characters of the window (default 2000, at most 16384)."),
            ),
        ),
        OperationSpec(
            "network.body",
            "One body as text (protobuf decoded to JSON where a schema applies) or written to a file. Binary bodies that do not decode need output.",
            Scope.APP,
            listOf(
                ParamSpec("id", ParamType.STRING, "Entry id from network.list.", required = true, positional = true),
                PART,
                ParamSpec("output", ParamType.STRING, "Write the body to this file instead of returning text; the result gives path, size and sha256.", path = true, cliShort = "-o"),
                ParamSpec("raw", ParamType.BOOLEAN, "With output: keep the bytes as sent on the wire (compressed), instead of decoded."),
                ParamSpec("structured", ParamType.BOOLEAN, "With output: write the decoded JSON of a protobuf body instead of its bytes."),
            ),
        ),
        OperationSpec("network.clear", "Delete the app's captured network history on the device. What this computer has not archived yet is copied first; the result says what could not be kept.", Scope.APP),
        OperationSpec(
            "network.history",
            "How much network history this app has on the device and on this computer: entries, size and time span of each, how much of the device's part is already archived here, the keep-on-device budget and the warning size, and the archive per installation and epoch. Use it before clearing or deleting archive, or when a statement says the device history is large.",
            Scope.APP,
        ),
        OperationSpec(
            "network.history.set",
            "Change this app's keep-on-device budget (the device removes what this computer archived, oldest first, until it fits) and its warning size (over it, answers and the plugin say so). At least 16 MB each; the warning size cannot be under the budget.",
            Scope.APP,
            listOf(
                ParamSpec("keep", ParamType.STRING, "Keep-on-device budget, e.g. 128MB or 1GB."),
                ParamSpec("warn", ParamType.STRING, "Warning size, e.g. 512MB."),
            ),
        ),
        OperationSpec(
            "network.export",
            "Write the entries network.list selects (all pages, same filters) to a HAR 1.2 file that browsers' developer tools and proxies open: headers, timings, bodies (binary as base64), WebSocket connections with their messages. The result counts entries, messages and bodies, and bodies left out (each says why in the file).",
            Scope.APP,
            listOf(ParamSpec("output", ParamType.STRING, "The .har file to write.", required = true, path = true, cliShort = "-o")) + NETWORK_FILTERS + listOf(
                ParamSpec("sinceMs", ParamType.LONG, "Only entries at or after this epoch millisecond."),
                ParamSpec("untilMs", ParamType.LONG, "Only entries at or before this epoch millisecond."),
                ParamSpec("bodyContains", ParamType.STRING, "Text inside a body or payload, case ignored (as body: in q)."),
                RUNS,
                ARCHIVE,
                ARCHIVE_SCOPE,
                ParamSpec("unredacted", ParamType.BOOLEAN, "Write the file with secrets as they are. Only the Android Studio plugin may ask for this; every other client gets the file as the agents' setting says (redacted, with fingerprints, unless it is off in the plugin's settings)."),
                ParamSpec("q", ParamType.STRING, "Query line; its filters select what is written (search words hide nothing). See network.list.", cliShort = "-q", cliName = "query"),
                ParamSpec("ignoreSavedFilters", ParamType.BOOLEAN, "Do not apply the app's saved filters to this call (they stay saved); by default they apply and the result names them.", cliName = "no-saved-filters"),
            ),
        ),
        OperationSpec(
            "network.watch", "Follow new network entries as they happen, until interrupted. With history=current, the running process's entries come first.", Scope.APP,
            NETWORK_FILTERS + ParamSpec("history", ParamType.ENUM, "current: first the entries of the app's running process (e.g. its start-up traffic), then new ones; with archive, first every run's entries this computer keeps, oldest first; none (default): only new ones.", enumValues = listOf("current", "none")) +
                ParamSpec("q", ParamType.STRING, "Query line, as in network.list: its filters apply, and search words list only the entries holding them (each with its hits).", cliShort = "-q", cliName = "query") +
                ParamSpec("archive", ParamType.BOOLEAN, "Every run: also entries of earlier runs that reach this computer later (e.g. a fresh daemon catching up the device's journal). Without it, only the app's current run (since its process last started); the answer's scope says how much more is kept.") +
                TYPOS +
                ParamSpec("ignoreSavedFilters", ParamType.BOOLEAN, "Do not apply the app's saved filters to this call (they stay saved); by default they apply and the result names them.", cliName = "no-saved-filters"),
            streaming = true, cliOnly = true,
        ),
        OperationSpec(
            "network.script.set",
            "Add a network script to the app's list, or replace one (give its id: it keeps its place in the list, and only its counters start again). " +
                "Scripts run in list order and each sees the previous one's result; they are listed with network.script.list. " +
                "JavaScript, an ES6 subset (Rhino): no async/Promise, URL, console or setTimeout. " +
                "Define any of onRequest(req), onResponse(res, req), onWsSend(msg, conn), onWsReceive(msg, conn); a script with none is rejected. " +
                "req: url, method, headers (an object, names spelled as the library sends them), library, id; res: status, headers; both read their body with text(), bytes() or json(). " +
                "msg: text, binary, bytes(); conn: url, library, id, push(message, {delayMs}), close() (cuts the connection the way a network failure does: the app's client sees an abnormal close). " +
                "Effects: sleep(ms) delays (it blocks the thread making the call); hold(ms) (onWsReceive only) delivers the message that long after it arrived, without holding up the ones behind it from being read, in order; to change traffic set fields (req.url/method/headers/body, res.status/headers/body, msg.text/bytes) and return the object; " +
                "return respond({status, headers, body}) answers without the network (onRequest only); return drop() fails the call (the app sees a network failure) or drops the message; " +
                "throttle(bytesPerSecond) slows a response body (onResponse only). " +
                "Returning nothing changes nothing; returning null, or a plain object such as {delayMs: 2000} or {respond: …}, does nothing either. " +
                "Also: description(text) (a short line stored on the entry), log(...), state.get/set/delete/clear (kept between calls), push(conn, message), connections(), every(ms, fn), after(ms, fn), cancel(id). " +
                "Bodies are raw bytes: protobuf is not decoded for the script. " +
                "Example: function onRequest(req) { if (req.url.includes(\"/login\")) { description(\"login down\"); return respond({status: 503, body: \"down\"}); } } " +
                "Scripts persist across app restarts (they apply from the first request, before any client connects) until removed; an app update or a data clear removes them. " +
                "Calls already in flight keep the scripts they started with. A handler error never breaks traffic: the call passes unchanged and the error goes to network.script.logs; " +
                "after installing, check errors in network.script.status and read network.script.logs. Give source or path.",
            Scope.APP,
            listOf(
                ParamSpec("source", ParamType.STRING, "Script source text."),
                ParamSpec("path", ParamType.STRING, "Script file on this machine.", positional = true, path = true),
                ParamSpec("name", ParamType.STRING, "The name shown in the list (default: the file's name, else \"script\")."),
                ParamSpec("origin", ParamType.ENUM, "Who made it: user (default) or rule (a rule of the sidecar's rule editor; its source starts with a \"// dta-rule\" header).", enumValues = listOf("user", "rule")),
                ParamSpec("id", ParamType.STRING, "Replace the script with this id (from network.script.list) instead of adding one."),
            ),
            agentNote = "The full API with recipes: resource dta://network/script-api.",
        ),
        OperationSpec(
            "network.script.list",
            "The app's network scripts in the order they run: id, name, origin (user or rule), enabled, installedAtMs, persisted (false: it will not survive a restart), handlers, " +
                "this process run's counts of invocations, changes (a rule's \"hits\") and errors per script (the errors themselves are in network.script.logs), unavailable (why it cannot apply). " +
                "Sources are left out: network.script.status gives one script with its source.",
            Scope.APP,
        ),
        OperationSpec(
            "network.script.status",
            "One network script with its source (edit it and set it again with its id to change it): the fields of network.script.list for it, plus source and notApplied (libraries whose traffic it cannot reach).",
            Scope.APP,
            listOf(ParamSpec("id", ParamType.STRING, "The script's id, as network.script.list gives it.", required = true, positional = true)),
        ),
        OperationSpec(
            "network.script.enable",
            "Turn one network script on, or off with off: a script that is off stays listed and saved and does not run (its timers stop); its counters stay.",
            Scope.APP,
            listOf(
                ParamSpec("id", ParamType.STRING, "The script's id, as network.script.list gives it.", required = true, positional = true),
                ParamSpec("off", ParamType.BOOLEAN, "Turn it off instead of on."),
            ),
        ),
        OperationSpec(
            "network.script.remove",
            "Remove one network script: new traffic is no longer touched by it, its timers stop, and it does not come back after a restart. Calls already in flight finish under it.",
            Scope.APP,
            listOf(ParamSpec("id", ParamType.STRING, "The script's id, as network.script.list gives it.", required = true, positional = true)),
        ),
        OperationSpec(
            "network.script.clear",
            "Remove every network script of the app, or with origin only the user's or only the rules'. Returns how many were removed.",
            Scope.APP,
            listOf(ParamSpec("origin", ParamType.ENUM, "Only the scripts of this origin.", enumValues = listOf("user", "rule"))),
        ),
        OperationSpec(
            "network.script.logs",
            "The scripts' log(...) lines and their handler errors, each error naming the script, the handler and the entry id, oldest first; pass the result's next as since for newer lines (skipped counts lines lost). " +
                "Read it after installing: a handler that throws, returns null, or describes a call it did not change leaves traffic as it was and says so only here.",
            Scope.APP,
            listOf(
                ParamSpec("since", ParamType.LONG, "Only lines after this sequence number (the next value of a previous call)."),
                ParamSpec("id", ParamType.STRING, "Only this script's lines."),
            ),
        ),
        OperationSpec(
            "network.ws.push",
            "Push a message into an open WebSocket connection of the app, as if the server sent it: the app's listener receives it through the library. " +
                "It is delivered on the library's reading thread when a frame arrives (DTA pings the server where the library allows), otherwise from DTA's thread after waitMs; " +
                "the history shows it as an incoming message marked injected. Blocks until delivered.",
            Scope.APP,
            listOf(
                ParamSpec("connection", ParamType.STRING, "WebSocket connection id (network.list with kinds ws-connection, or q kind:ws-connection status:open). Optional when the app has exactly one open connection."),
                ParamSpec("text", ParamType.STRING, "Text message.", positional = true),
                ParamSpec("base64", ParamType.STRING, "Binary message, base64. Give text or base64."),
                ParamSpec("waitMs", ParamType.LONG, "How long to wait for a frame on the library's reading thread before delivering from DTA's thread (default 1000; 0 delivers now)."),
            ),
        ),
        OperationSpec(
            "network.schema.add",
            "Add (or replace) a protobuf schema set for the app, from .proto sources (no protoc needed) or a compiled descriptor set, so its binary bodies decode to JSON. Give paths or sources.",
            Scope.APP,
            listOf(
                ParamSpec("name", ParamType.STRING, "Name of the schema set.", required = true, positional = true),
                ParamSpec("paths", ParamType.STRING_LIST, ".proto files, directories of them, or one descriptor-set file on this machine.", positional = true, path = true),
                ParamSpec("sources", ParamType.STRING_MAP, ".proto sources by relative path (path → text), for imports to resolve."),
            ),
        ),
        OperationSpec(
            "network.schema.sync",
            "Take the app's protobuf schemas from a project: every .proto file under the folder (src/*/proto roots resolve imports across modules), as one set replacing what this folder gave before. Then add mappings from the code with network.mapping.add (which endpoint sends or returns which message type). Reports files that do not compile and message types nothing maps yet.",
            Scope.APP,
            listOf(
                ParamSpec("folder", ParamType.STRING, "The project folder on this machine, usually the repository root.", positional = true, path = true),
                ParamSpec("sources", ParamType.STRING_MAP, ".proto sources by import path (path → text), when a client read them itself (the IDE: dependencies' protos)."),
                ParamSpec("origin", ParamType.STRING, "With sources: the project they came from (its path)."),
                ParamSpec("mappings", ParamType.STRING, "With sources: derived mappings as JSON (the IDE: from Retrofit declarations), each with its code location."),
            ),
        ),
        OperationSpec("network.schema.list", "List the app's protobuf schema sets and their message types.", Scope.APP),
        OperationSpec(
            "network.schema.remove", "Remove a schema set; the result lists mappings that used it and are now broken.", Scope.APP,
            listOf(ParamSpec("name", ParamType.STRING, "Name of the schema set.", required = true, positional = true)),
        ),
        OperationSpec(
            "network.mapping.add",
            "Map a protobuf message type to traffic: which bodies (URL glob, part, optional method or direction) decode with which type.",
            Scope.APP,
            listOf(
                ParamSpec("urlPattern", ParamType.STRING, "Glob over the full URL; * is any run of characters.", required = true),
                ParamSpec("part", ParamType.ENUM, "request, response or message.", required = true, enumValues = listOf("request", "response", "message")),
                ParamSpec("schema", ParamType.STRING, "Schema set name.", required = true),
                ParamSpec("type", ParamType.STRING, "Fully qualified message type.", required = true),
                ParamSpec("method", ParamType.STRING, "HTTP method (request and response parts only)."),
                ParamSpec("direction", ParamType.ENUM, "Message direction (message part only).", enumValues = listOf("out", "in")),
            ),
        ),
        OperationSpec("network.mapping.list", "List the app's mappings (with the reason when broken), then the built-in OTLP rules.", Scope.APP),
        OperationSpec(
            "network.mapping.remove", "Remove a mapping; its bodies return as raw bytes.", Scope.APP,
            listOf(ParamSpec("id", ParamType.STRING, "Mapping id from network.mapping.list.", required = true, positional = true)),
        ),
        OperationSpec(
            "network.format.add",
            "Say how the app's own WebSocket protocol is built, for the sockets a URL glob matches: a regex with named groups (kind, id, topic, payload) and/or field paths into JSON. " +
                "From then on network.list and network.entry give each matching text message an envelope (format = the rule's name, kind, id, topic, payload), before DTA's built-in formats. " +
                "Try it first with network.format.test.",
            Scope.APP,
            RULE_PARAMS,
        ),
        OperationSpec(
            "network.format.test",
            "Try a format rule on a connection's latest text messages without keeping it: how many it reads, a few envelopes it read, texts it did not read.",
            Scope.APP,
            RULE_PARAMS + ParamSpec("connection", ParamType.STRING, "ws-connection id from network.list; default the newest connection whose URL urlPattern matches."),
        ),
        OperationSpec("network.format.list", "List the app's WebSocket message format rules.", Scope.APP),
        OperationSpec(
            "network.format.remove", "Remove a format rule; its messages return to DTA's built-in formats.", Scope.APP,
            listOf(ParamSpec("id", ParamType.STRING, "Rule id from network.format.list.", required = true, positional = true)),
        ),
        OperationSpec(
            "network.filters.list",
            "The app's saved network filters and the ones it had before. Saved filters apply to every network list, search and export unless the call says ignoreSavedFilters; results name the ones that applied.",
            Scope.APP,
        ),
        OperationSpec(
            "network.filters.add",
            "Save filters for this app: words of the query language (-host:telemetry.example.test status:2xx). They survive restarts and apply to every client. A saved filter of the same key as a new one is replaced. run:, since: and until: belong to one session and are refused.",
            Scope.APP,
            listOf(ParamSpec("words", ParamType.STRING, "The filter words, separated by spaces.", required = true, positional = true, cliWords = true)),
        ),
        OperationSpec(
            "network.filters.remove",
            "Stop applying a saved filter; it stays among the app's recent ones.",
            Scope.APP,
            listOf(ParamSpec("word", ParamType.STRING, "The filter word as network.filters.list gives it.", required = true, positional = true, cliWords = true)),
        ),
        OperationSpec(
            "links.list",
            "Links (deep links, App Links, any intent with a URI) that reached an activity of the app: the URI, how it was delivered (cold-start, created, new-intent, from-recents), the activity, who sent it, the extras. Newest first, from the same history as the network traffic (runs, archive).",
            Scope.APP,
            listOf(
                ParamSpec("uri", ParamType.STRING, "Case-insensitive substring of the URI."),
                ParamSpec("activity", ParamType.STRING, "Case-insensitive substring of the receiving activity's class."),
                ParamSpec("delivery", ParamType.ENUM, "How it reached the activity.", enumValues = listOf("cold-start", "created", "new-intent", "from-recents")),
                RUNS,
                ParamSpec("sinceMs", ParamType.LONG, "Only links at or after this epoch millisecond."),
                ParamSpec("limit", ParamType.INT, "Page size, 1..1000 (default 100)."),
                ParamSpec("before", ParamType.STRING, "Cursor: the next value of a previous page."),
                ARCHIVE,
                ARCHIVE_SCOPE,
            ),
            cliPathOverride = listOf("links", "list"),
        ),
        OperationSpec(
            "links.entry",
            "One link that reached the app, in full: URI parts, action, categories, flags, every extra (or why it could not be read), the activity, delivery and referrer.",
            Scope.APP,
            listOf(
                ParamSpec("id", ParamType.STRING, "The link's id from links.list.", required = true, positional = true),
            ),
            cliPathOverride = listOf("links", "entry"),
        ),
        OperationSpec(
            "links.open",
            "Open a URI on the device (ACTION_VIEW) and say who received it: the app (with the link's record), another app, the system's chooser, or nothing, with why. For an https link the app did not get, its App Links state explains it.",
            Scope.DEVICE,
            listOf(
                ParamSpec("uri", ParamType.STRING, "The URI to open, e.g. myapp://item/42 or https://example.com/item/42.", required = true, positional = true),
                ParamSpec("package", ParamType.STRING, "The app it is meant for: its record is awaited, and its App Links state explains an https link it did not get."),
                ParamSpec("only", ParamType.BOOLEAN, "Only that app may open it (skips the chooser and App Links verification)."),
            ),
            cliPathOverride = listOf("links", "open"),
        ),
        OperationSpec(
            "links.verification",
            "The app's App Links: every host it declares for automatic verification, whether Android verified it (and why not), and whether the user allowed the app to open it. Why an https link opens in the browser instead of the app.",
            Scope.APP,
            cliPathOverride = listOf("links", "verification"),
        ),
        OperationSpec(
            "timeline.events",
            "Everything the app did, in order, from every source: clicks and back, windows, dialogs and toasts, elements that came and went, network requests, navigation, screen changes and the app's own events. Each event lists its known causes. Pass since (the next cursor of a previous read) to get only what happened after it.",
            Scope.APP,
            listOf(
                ParamSpec("since", ParamType.STRING, "Cursor: the next value of a previous read; end: only the cursor after everything kept. Omit to start from the oldest kept event."),
                ParamSpec("sinceMs", ParamType.LONG, "Only events at or after this epoch millisecond (device clock)."),
                TIMELINE_SOURCES,
                TIMELINE_KINDS,
                ParamSpec("limit", ParamType.INT, "Page size, 1..500 (default 100). With part: the characters of the window (default 2000, at most 16384)."),
                ParamSpec("compact", ParamType.BOOLEAN, "One line per event: time, source, kind, summary and #id. Open an event by its id."),
                ParamSpec("part", ParamType.STRING, "A long text an answer showed as a window (<event id>/<field path>, from its omitted value item): read that text on from offset."),
                ParamSpec("offset", ParamType.INT, "With part: the first character of the window (default 0)."),
                TIMELINE_IGNORE_SAVED,
            ),
        ),
        OperationSpec(
            "timeline.watch", "Follow the app's timeline as it happens, until interrupted. With history=current, the kept events come first.", Scope.APP,
            listOf(
                TIMELINE_SOURCES,
                TIMELINE_KINDS,
                ParamSpec("history", ParamType.ENUM, "current: first the kept events, then new ones; none (default): only new ones.", enumValues = listOf("current", "none")),
                TIMELINE_IGNORE_SAVED,
            ),
            streaming = true, cliOnly = true,
        ),
        OperationSpec(
            "timeline.causes",
            "Why an event happened, and what it led to. Each link says how it is known: exact (from recorded data, e.g. a request issued while a click was handled), declared (stated by the app), or inferred (from timing and matching data, only with inferred=true). Events without a known cause say so, with how many inferred candidates exist.",
            Scope.APP,
            listOf(
                ParamSpec("event", ParamType.STRING, "An event id from timeline.events.", required = true, positional = true),
                ParamSpec("direction", ParamType.ENUM, "causes (default): back to the roots; effects: forward to what followed from it.", enumValues = listOf("causes", "effects")),
                ParamSpec("depth", ParamType.INT, "How many links to follow, 1..32 (default 8)."),
                ParamSpec("inferred", ParamType.BOOLEAN, "Also follow inferred links (timing and matching data); they are marked inferred."),
                ParamSpec("part", ParamType.STRING, "A long text an answer showed as a window (<event id>/<field path>, from its omitted value item): read that text on from offset."),
                ParamSpec("offset", ParamType.INT, "With part: the first character of the window (default 0)."),
                ParamSpec("limit", ParamType.INT, "With part: characters of the window (default 2000, at most 16384)."),
                TIMELINE_IGNORE_SAVED,
            ),
        ),
        OperationSpec(
            "timeline.sequence",
            "The session as one sequence, in time order: taps, back, navigation, requests and responses, screens by name, windows, toasts, socket traffic, process starts and ends. Nothing is grouped; the page lists named flows and each step names those holding it by time. A step is linked only by a recorded cause; requests with none stand without one. Runs of received socket messages are one row (tick ×3). Reads what is already recorded.",
            Scope.APP,
            listOf(
                ParamSpec("q", ParamType.STRING, "Query line: method:, status:, host:, url:, kind:, since:, until: (and bare GET/POST…, http, ws; -key:value leaves matches out) keep matching rows, a response with its request; other words mark the rows holding them.", cliShort = "-q", cliName = "query"),
                ParamSpec("limit", ParamType.INT, "The newest rows, 1..2000 (default 200)."),
                ParamSpec("sinceMs", ParamType.LONG, "Only rows at or after this epoch millisecond (device clock)."),
                ParamSpec("flow", ParamType.STRING, "Only this flow's rows: an id, or a name only one flow has."),
                TIMELINE_KINDS,
                TIMELINE_IGNORE_SAVED,
            ),
        ),
        OperationSpec(
            "timeline.hidden",
            "The network entries the app's saved network filters hide from its timeline now, by entry id (a request and its response share one), and the entries the history no longer holds, which are shown unjudged. For a view that follows the timeline live; the other timeline answers apply the filters themselves.",
            Scope.APP,
            listOf(TIMELINE_IGNORE_SAVED),
        ),
        OperationSpec(
            "timeline.flow.start",
            "Start a named flow: what is recorded from now until it ends is in it, background traffic included. A row is in a flow by its time only, not by a proved cause. One flow records at a time: starting another ends the first, and the answer says so. Flows survive process and daemon restarts. Needs the app running; nothing is added to the app.",
            Scope.APP,
            listOf(ParamSpec("name", ParamType.STRING, "At most 80 characters; Flow N when left out.", positional = true, cliWords = true)),
        ),
        OperationSpec(
            "timeline.enabled",
            "Whether the app records its timeline (feature 056: off by default). Without set: the state. on: record from now and from every app start; off: stop (from the app's next start). Kept by the app across restarts.",
            Scope.APP,
            listOf(ParamSpec("set", ParamType.ENUM, "on or off for this app; leave out to read.", enumValues = listOf("on", "off"), positional = true)),
        ),
        OperationSpec(
            "web.capture",
            "Browser capture (feature 060, off by default): whether DTA records the app's WebView pages and the Custom Tabs it opens. Without set: the state. " +
                "webview-on also makes the app's WebViews debuggable from its start (a background thread; it loads the WebView provider at start). Kept by the app across restarts. " +
                "Captured traffic is in network.list as library webview or custom-tab. Other browser tabs are never recorded.",
            Scope.APP,
            listOf(ParamSpec("set", ParamType.ENUM, "Turn one source on or off; leave out to read.", enumValues = listOf("webview-on", "webview-off", "tabs-on", "tabs-off"), positional = true)),
        ),
        OperationSpec(
            "web.status",
            "What browser capture is doing for the app: each source off, waiting, capturing or unavailable (why), the pages followed (partial when they loaded before DTA attached) and the forwarded DevTools endpoints.",
            Scope.APP,
        ),
        OperationSpec(
            "web.reload",
            "Reload a followed page so it is captured whole (a page that loaded before DTA attached is partial). The page reloads in the app.",
            Scope.APP,
            listOf(ParamSpec("page", ParamType.STRING, "The page id from web.status.", required = true, positional = true)),
        ),
        OperationSpec(
            "web.devtools",
            "The app's DevTools endpoints forwarded to this machine (WebView, and the browser while Custom Tabs capture is on), for chrome://inspect or chrome-devtools-mcp --browserUrl. Works while the app has a WebView open.",
            Scope.APP,
        ),
        OperationSpec("timeline.flow.end", "End the flow that is recording, after the newest row recorded. Works with the app gone.", Scope.APP),
        OperationSpec(
            "timeline.flow.list",
            "The app's flows on this device, oldest first, with how many kept rows each holds by time and whether older ones are no longer kept. They stay until removed.",
            Scope.APP,
        ),
        OperationSpec(
            "timeline.flow.rename", "Rename a flow; every client shows the new name.", Scope.APP,
            listOf(
                ParamSpec("flow", ParamType.STRING, "An id, or a name only one flow has.", required = true),
                ParamSpec("name", ParamType.STRING, "The new name, at most 80 characters.", required = true, positional = true, cliWords = true),
            ),
        ),
        OperationSpec(
            "timeline.flow.remove", "Remove a flow's highlight. Nothing recorded is deleted.", Scope.APP,
            listOf(ParamSpec("flow", ParamType.STRING, "An id, or a name only one flow has.", required = true, positional = true)),
        ),
        OperationSpec(
            "state.current",
            "What the app is in now: every facet from every source that is on (the screen's structure, open windows, navigation, the app's own facets), with its source and when it changed, and each source's status.",
            Scope.APP, emptyList(), cliPathOverride = listOf("state"),
        ),
        OperationSpec(
            "state.graph",
            "The states the app went through in this run and the transitions between them, grouped by the facets you choose (fewer facets give coarser states). Each transition names the events that triggered it and their causes; transitions without a known cause are marked.",
            Scope.APP,
            listOf(
                STATE_FACETS,
                ParamSpec("minHoldMs", ParamType.LONG, "Merge states held for less than this into the next one (default 0)."),
                ParamSpec("inferred", ParamType.BOOLEAN, "Give inferred causes to transitions that have no known cause; they are marked inferred."),
            ),
            cliPathOverride = listOf("state", "graph"),
        ),
        OperationSpec(
            "state.path",
            "The shortest path the app was seen to take from one state to another (to the current state by default), with the events on each step.",
            Scope.APP,
            listOf(
                ParamSpec("from", ParamType.STRING, "A state id or label from state graph.", required = true),
                ParamSpec("to", ParamType.STRING, "A state id or label; the current state when omitted."),
                STATE_FACETS,
            ),
            cliPathOverride = listOf("state", "path"),
        ),
        // Feature 027: the app's stores — databases, preferences, DataStore, files.
        OperationSpec(
            "data.list",
            "The app's databases (SQLite, Room, SQLCipher), SharedPreferences (plain and encrypted), DataStore files and file roots, each with how DTA reaches it: live (through the app's own open object: no key needed, the app sees writes at once), file (DTA opens it), or unreadable (why, and what to do).",
            Scope.APP,
        ),
        OperationSpec(
            "data.db.schema",
            "A database's tables, views, indexes and triggers with columns, primary keys and row counts.",
            Scope.APP,
            listOf(STORE, PASSPHRASE),
        ),
        OperationSpec(
            "data.db.query",
            "Run a query (SELECT, PRAGMA, WITH …) on a database; rows come in pages with the total. Blobs show size and their first bytes unless blobs=full.",
            Scope.APP,
            listOf(
                STORE,
                ParamSpec("sql", ParamType.STRING, "The query.", required = true, positional = true),
                ParamSpec("args", ParamType.STRING_LIST, "Values for ? placeholders, in order (bound as text; SQLite converts by column affinity)."),
                ParamSpec("offset", ParamType.INT, "First row of the page (default 0)."),
                ParamSpec("limit", ParamType.INT, "Rows per page, 1..1000 (default 100). An agent's page also stops where its answer would outgrow the overview and says where to read on (offset); output writes every row."),
                ParamSpec("blobs", ParamType.ENUM, "prefix (default): size and first 32 bytes as hex; full: whole blobs as base64.", enumValues = listOf("prefix", "full")),
                PASSPHRASE,
            ),
        ),
        OperationSpec(
            "data.db.exec",
            "Run a statement that changes a database (INSERT, UPDATE, DELETE, CREATE, …); the result says how many rows changed. Through the app's open Room database, Room's observers are told so the app's screens follow.",
            Scope.APP,
            listOf(
                STORE,
                ParamSpec("sql", ParamType.STRING, "The statement.", required = true, positional = true),
                ParamSpec("args", ParamType.STRING_LIST, "Values for ? placeholders, in order (bound as text)."),
                PASSPHRASE,
            ),
        ),
        OperationSpec(
            "data.prefs.read",
            "All keys of a SharedPreferences file (encrypted ones decrypted) or a Preferences DataStore, with types and values.",
            Scope.APP,
            listOf(STORE),
        ),
        OperationSpec(
            "data.prefs.set",
            "Set one key of a SharedPreferences file or Preferences DataStore to a typed value, through the app's own instance when it has one (its listeners and flows fire).",
            Scope.APP,
            listOf(
                STORE,
                ParamSpec("key", ParamType.STRING, "The key.", required = true, positional = true),
                ParamSpec("value", ParamType.STRING, "The value as text (stringSet: a JSON array of strings; bytes: base64).", required = true, positional = true),
                ParamSpec("type", ParamType.ENUM, "The value's type; by default the key's current type, else string.", enumValues = listOf("string", "int", "long", "float", "boolean", "stringSet", "double", "bytes")),
            ),
        ),
        OperationSpec(
            "data.prefs.remove",
            "Remove keys from a SharedPreferences file or Preferences DataStore.",
            Scope.APP,
            listOf(STORE, ParamSpec("keys", ParamType.STRING_LIST, "The keys.", required = true, positional = true)),
        ),
        OperationSpec(
            "data.proto.read",
            "A Proto DataStore's message, decoded by field number, or by a message type of the app's protobuf schemas (network.schema.add or network.schema.sync).",
            Scope.APP,
            listOf(STORE, ParamSpec("type", ParamType.STRING, "Message type (full name) to decode with.")),
        ),
        OperationSpec(
            "data.proto.write",
            "Replace a Proto DataStore's message with JSON encoded by a message type of the app's protobuf schemas, through the app's own DataStore when it has one.",
            Scope.APP,
            listOf(
                STORE,
                ParamSpec("type", ParamType.STRING, "Message type (full name).", required = true),
                ParamSpec("json", ParamType.STRING, "The message as JSON (proto3 JSON names).", required = true, positional = true),
            ),
        ),
        OperationSpec(
            "data.files.list",
            "One folder of the app's files: names, sizes, modified times; folders with their entry counts. Paths are data:/… (the app's private folder) or external:/… (its app-specific external folder).",
            Scope.APP,
            listOf(
                ParamSpec("path", ParamType.STRING, "The folder (default data:/).", positional = true),
                ParamSpec("offset", ParamType.INT, "First entry (default 0)."),
                ParamSpec("limit", ParamType.INT, "Entries per page (default 500)."),
            ),
        ),
        OperationSpec(
            "data.files.read",
            "A file of the app: text inline when short, otherwise written to output on this machine.",
            Scope.APP,
            listOf(
                ParamSpec("path", ParamType.STRING, "The file (data:/… or external:/…).", required = true, positional = true),
                ParamSpec("output", ParamType.STRING, "Write the file here; the result gives size and sha256.", path = true, cliShort = "-o"),
            ),
        ),
        OperationSpec(
            "data.files.write",
            "Write a file of the app (created or replaced, folders made as needed) from text, base64 or a file on this machine.",
            Scope.APP,
            listOf(
                ParamSpec("path", ParamType.STRING, "The file (data:/… or external:/…).", required = true, positional = true),
                ParamSpec("text", ParamType.STRING, "Text content (UTF-8)."),
                ParamSpec("base64", ParamType.STRING, "Binary content, base64."),
                ParamSpec("input", ParamType.STRING, "A file on this machine to copy.", path = true, cliShort = "-i"),
            ),
        ),
        OperationSpec(
            "data.files.mkdir",
            "Create a folder of the app (and its parents).",
            Scope.APP,
            listOf(ParamSpec("path", ParamType.STRING, "The folder (data:/… or external:/…).", required = true, positional = true)),
        ),
        OperationSpec(
            "data.files.delete",
            "Delete a file or a folder with everything in it.",
            Scope.APP,
            listOf(ParamSpec("path", ParamType.STRING, "The file or folder (data:/… or external:/…).", required = true, positional = true)),
        ),
        // Feature 028: what the running process holds.
        OperationSpec("runtime.activities", "The app's activities: class, lifecycle state, task, focus, intent, and their fragments with state, tag and arguments.", Scope.APP),
        OperationSpec(
            "runtime.navigation",
            "Every navigation host of the app: AndroidX Navigation controllers (Compose and fragment NavHost) with their back stacks (route, arguments, lifecycle) and graphs (destinations, routes, arguments, deep links, start), and Navigation 3 back stacks.",
            Scope.APP,
        ),
        OperationSpec(
            "runtime.navigate",
            "Navigate a NavController to a route (product/42) or a deep link URI. With one controller it is chosen; otherwise give host from runtime.navigation.",
            Scope.APP,
            listOf(
                ParamSpec("route", ParamType.STRING, "The route to navigate to.", positional = true),
                ParamSpec("uri", ParamType.STRING, "A deep link to navigate to instead of a route."),
                ParamSpec("host", ParamType.STRING, "The host id from runtime.navigation."),
            ),
        ),
        OperationSpec(
            "runtime.back",
            "Go back one entry on a navigation host (popBackStack, or the top key off a Navigation 3 stack).",
            Scope.APP,
            listOf(ParamSpec("host", ParamType.STRING, "The host id from runtime.navigation (optional with one host).")),
        ),
        OperationSpec(
            "runtime.viewmodels",
            "The app's live ViewModels: class, key, owner, and their properties (StateFlow, LiveData, Compose State, fields) and SavedStateHandle entries; editable ones are marked. Concise form (agents): each property in one line (`short`) with the `part` that opens it with runtime.viewmodel. Detailed form: values as JSON.",
            Scope.APP,
            listOf(ParamSpec("filter", ParamType.STRING, "Only ViewModels whose class name contains this.", positional = true)),
        ),
        OperationSpec(
            "runtime.viewmodel",
            "Open a ViewModel or a part of its state by the id runtime.viewmodels gives (`part`): a ViewModel id, or <id>/<property>/<path inside> (cart/items/3/price). The answer is detailed: the value to `depth` (default 2), and each child with its own part where there is more. A list or map opens a page by `offset` and `limit` and states its total; a long text opens a window of characters the same way.",
            Scope.APP,
            listOf(
                ParamSpec("part", ParamType.STRING, "The ViewModel id or a part from runtime.viewmodels or from an opened part.", required = true, positional = true),
                ParamSpec("depth", ParamType.INT, "Levels of the value to include (default 2)."),
                ParamSpec("offset", ParamType.INT, "First item of a list or map, or first character of a text (default 0)."),
                ParamSpec("limit", ParamType.INT, "Items (default 50) or characters (default 2000) to return."),
            ),
        ),
        OperationSpec(
            "runtime.vm.set",
            "Set a ViewModel property to a JSON value: a MutableStateFlow, MutableLiveData, MutableState or var field, or a field inside a data-class value (path state.coupon), rebuilt with copy. The app's observers see it.",
            Scope.APP,
            listOf(
                ParamSpec("viewModel", ParamType.STRING, "The ViewModel id from runtime.viewmodels.", required = true, positional = true),
                ParamSpec("path", ParamType.STRING, "The property path (as runtime.viewmodels lists it).", required = true, positional = true),
                ParamSpec("value", ParamType.STRING, "The value as JSON (\"text\", 3, true, null, {…}).", required = true, positional = true),
            ),
        ),
        OperationSpec(
            "runtime.saved.set",
            "Set a key of a ViewModel's SavedStateHandle to a JSON value.",
            Scope.APP,
            listOf(
                ParamSpec("viewModel", ParamType.STRING, "The ViewModel id from runtime.viewmodels.", required = true, positional = true),
                ParamSpec("key", ParamType.STRING, "The key.", required = true, positional = true),
                ParamSpec("value", ParamType.STRING, "The value as JSON.", required = true, positional = true),
            ),
        ),
        OperationSpec(
            "runtime.memory",
            "The app's memory: Java heap used and max, native heap, PSS, garbage collections.",
            Scope.APP,
            listOf(ParamSpec("gc", ParamType.BOOLEAN, "Run a garbage collection first.")),
        ),
        OperationSpec(
            "runtime.threads",
            "The app's threads: name, state, daemon, priority, group, and stacks.",
            Scope.APP,
            listOf(ParamSpec("stacks", ParamType.BOOLEAN, "Include each thread's stack (default true)."), ParamSpec("filter", ParamType.STRING, "Only threads whose name contains this.")),
        ),
        OperationSpec(
            "runtime.di",
            "The app's dependency-injection graphs (an overview for agents: each graph with its binding count and one line a binding, the id of each to open with binding) — Hilt components (and what Hilt injected into live activities and ViewModels), Metro graphs, Dagger components, Koin — each binding's type, kind (singleton, factory, scoped, instance, injected, assisted), qualifier, the runtime class of its instance and whether it was created yet. Nothing is created by reading.",
            Scope.APP,
            listOf(
                ParamSpec("filter", ParamType.STRING, "Only graphs or bindings whose framework, graph name or type contains this.", positional = true),
                ParamSpec("binding", ParamType.STRING, "Open one binding by the id the overview gives: its type, kind, qualifier, runtime class and creation, what it depends on and what uses it (each with its own id)."),
                ParamSpec("depth", ParamType.INT, "With binding: how many levels of what it depends on to include, 1..8 (default 1); each level is nested under the binding that needs it."),
            ),
        ),
        OperationSpec(
            "runtime.functions",
            "Functions the app registered with dta-state (DtaState.function) — invocable — and AndroidX AppFunctions declared in the APK.",
            Scope.APP,
        ),
        OperationSpec(
            "runtime.invoke",
            "Invoke a function the app registered with dta-state, with string arguments; returns its result.",
            Scope.APP,
            listOf(
                ParamSpec("id", ParamType.STRING, "The function id from runtime.functions.", required = true, positional = true),
                ParamSpec("args", ParamType.STRING_MAP, "Arguments by name."),
            ),
        ),
        OperationSpec(
            "runtime.heap.snapshot",
            "Take one heap snapshot of the app now: objects and shallow bytes per class, kept in the daemon for this app run (20 at most; named ones are kept over unnamed). It briefly stops the app's threads (usually 15-50 ms); the answer always states the pause and warns above 100 ms. It aborts itself at maxPause and then keeps nothing. One per 2 seconds per app. Nothing else takes a snapshot. Counts include boot-image and zygote objects (platform rows are not all the app's own). Not known: who keeps an object alive, retained size.",
            Scope.APP,
            listOf(
                ParamSpec("name", ParamType.STRING, "A name for the snapshot (unique in the run); named snapshots are not dropped to make room."),
                ParamSpec("gc", ParamType.BOOLEAN, "Run a garbage collection first, so unreachable objects are not counted."),
                ParamSpec("maxPause", ParamType.STRING, "Stop the walk if the app would be paused longer than this: 500ms, 3s, or milliseconds (default 1s)."),
            ),
            cliPathOverride = listOf("runtime", "heap", "snapshot"),
        ),
        OperationSpec(
            "runtime.heap.snapshots",
            "The heap snapshots kept for the app's run: id, name, time, pause, objects, bytes, and the ones dropped to make room. Takes no snapshot.",
            Scope.APP,
            cliPathOverride = listOf("runtime", "heap", "list"),
        ),
        OperationSpec(
            "runtime.heap.compare",
            "Compare two heap snapshots of one run: classes that appeared, are gone, grew or shrank, with count and bytes before, after and the difference, biggest change first. Own classes only unless origin is all; the answer says what the filters left out. Snapshots of different runs are refused. Takes no snapshot. Not known: who keeps an object alive, retained size.",
            Scope.APP,
            listOf(
                ParamSpec("a", ParamType.STRING, "The earlier snapshot: id (s1) or name; `empty` (or an empty text) shows b's classes alone.", required = true, positional = true),
                ParamSpec("b", ParamType.STRING, "The later snapshot: id or name.", required = true, positional = true),
                ParamSpec("origin", ParamType.ENUM, "Which classes: app (default), library, platform or all.", enumValues = listOf("app", "library", "platform", "all")),
                ParamSpec("package", ParamType.STRING, "Only classes whose fully qualified name starts with this text: io.x.Held matches io.x.HeldA and io.x.HeldB; ending in a dot (io.x.) it is a package and everything below it."),
                ParamSpec("top", ParamType.INT, "At most this many rows (default 30)."),
            ),
            cliPathOverride = listOf("runtime", "heap", "compare"),
        ),
        OperationSpec(
            "runtime.heap.instances",
            "The live instances of one class, now: id, shallow bytes, a link to DTA's own view when DTA has one (activity, ViewModel, NavController, DI binding) and its state where known (an activity that is destroyed but still held). It lists objects as they are at this call, not as they were at a snapshot. Ids last while the object lives. Takes no snapshot. Not known: who keeps an instance alive, retained size.",
            Scope.APP,
            listOf(
                ParamSpec("class", ParamType.STRING, "The class name as the snapshot shows it (com.example.Foo, byte[]).", required = true, positional = true),
                ParamSpec("offset", ParamType.INT, "Skip this many instances (default 0)."),
                ParamSpec("limit", ParamType.INT, "At most this many (default 50)."),
                ParamSpec("subclasses", ParamType.BOOLEAN, "Also the instances of the class's subclasses (and of an interface's implementations); each instance then states its own class."),
            ),
            cliPathOverride = listOf("runtime", "heap", "instances"),
        ),
        OperationSpec(
            "runtime.heap.fields",
            "The fields of one live instance: name, declaring class, type, static or not; strings and arrays by length. An array, a list, a set or a map opens as its elements, in pages (a map's with their keys). Field values only with values:true. Agents get every string and primitive value masked as [redacted len=N #fingerprint] (the agents' setting; names, types, lengths and nulls stay) and the answer says so. Takes no snapshot.",
            Scope.APP,
            listOf(
                ParamSpec("instance", ParamType.LONG, "The instance id from runtime.heap.instances.", required = true, positional = true),
                ParamSpec("values", ParamType.BOOLEAN, "Show field values (default: names, types and lengths only)."),
                ParamSpec("offset", ParamType.INT, "Of an array, a list, a set or a map: the first element to show (default 0); the answer's `omitted` says where to read on."),
                ParamSpec("limit", ParamType.INT, "Of an array, a list, a set or a map: how many elements to show, 1 to 1000 (default 1000)."),
                ParamSpec("internals", ParamType.BOOLEAN, "Of a list, a set or a map: show the object's own fields (its backing array, its size) instead of its elements."),
            ),
            cliPathOverride = listOf("runtime", "heap", "fields"),
        ),
        OperationSpec(
            "archive.list",
            "The network history this computer keeps after devices forgot it (cleared, data wiped, reinstalled, rolled back to an earlier state): devices › apps › installs › epochs, with dates, why each epoch closed, entry counts and size on disk.",
            Scope.NONE,
        ),
        OperationSpec(
            "archive.delete",
            "Delete archived network history: one epoch, one install, an app's whole archive, or everything closed before a time. Without confirm it only says what it would remove. The live history is never deleted here: clearing it on the device archives it.",
            Scope.NONE,
            listOf(
                ParamSpec("epoch", ParamType.STRING, "An epoch id from archive.list."),
                ParamSpec("installation", ParamType.LONG, "An install id from archive.list."),
                ParamSpec("packageName", ParamType.STRING, "An app's whole archive, on every device."),
                ParamSpec("closedBeforeMs", ParamType.LONG, "Every epoch closed before this epoch millisecond; with packageName, only that app's."),
                ParamSpec("store", ParamType.STRING, "With closedBeforeMs only: \"disk\" deletes from the history kept on disk and leaves this DTA run's session store alone."),
                ParamSpec("confirm", ParamType.BOOLEAN, "Delete for real; without it the answer only says what would go."),
            ),
        ),
        OperationSpec(
            "daemon.status", "The DTA service: version, uptime, adb, connected clients, devices and open app connections.", Scope.NONE,
        ),
        OperationSpec(
            "network.storage",
            "Where the network history is kept: in a session store that only this DTA run can read (the default), or on disk when \"Keep on disk\" is on, and what history on disk holds. The setting is changed from the plugin's settings only.",
            Scope.NONE,
        ),
        OperationSpec(
            "network.storage.set",
            "Turn \"Keep on disk\" on or off. Only the Android Studio plugin may do this: from here it is refused, so an agent cannot make DTA write history to disk.",
            Scope.NONE,
            listOf(ParamSpec("keepOnDisk", ParamType.BOOLEAN, "true to keep the network history on disk, false to keep it only while DTA runs (the default).", required = true)),
            cliOnly = true,
        ),
        OperationSpec("daemon.stop", "Stop the DTA service (it starts again with the next command).", Scope.NONE, cliOnly = true),
        OperationSpec(
            "agents.redaction",
            "Whether answers to agents (this command line, MCP tools) are redacted: secrets, tokens and personal data are masked as [redacted len=N #fingerprint] (equal values share a fingerprint; find a value with the query term redacted:#fingerprint). The setting is changed from the plugin's settings only; there is no per-call way to turn it off.",
            Scope.NONE,
        ),
        OperationSpec(
            "agents.redaction.set",
            "Turn redaction of answers to agents on or off. Only the Android Studio plugin may do this: from here it is refused, so an agent cannot turn it off.",
            Scope.NONE,
            listOf(ParamSpec("redaction", ParamType.BOOLEAN, "true to mask secrets in answers to agents (the default), false to show them.", required = true)),
            cliOnly = true,
        ),
    ).map(::withSharedParams).map { op -> if (op.name in REDACTED_FOR_AGENTS) op.copy(description = "${op.description} $REDACTION_NOTE") else op }
        .map { op -> if (op.name in APP_VALUES_REDACTED) op.copy(description = "${op.description} $APP_VALUES_NOTE") else op }

    private val byName = all.associateBy { it.name }

    operator fun get(name: String): OperationSpec = byName[name] ?: error("no operation $name")

    fun find(name: String): OperationSpec? = byName[name]

    /**
     * The operations offered to agents, their texts naming other operations by tool name
     * (`network_list`): an agent has no `network.list` to call.
     */
    val agentTools: List<OperationSpec> by lazy { all.filterNot { it.cliOnly }.map { op -> op.forAgents().mapTexts { textFor(Surface.AGENT, it) } } }

    /** Every operation as the CLI shows it, its texts naming other operations by command (`dta network list`). */
    val cliCommands: List<OperationSpec> by lazy { all.map { op -> op.mapTexts { textFor(Surface.CLI, it) } } }

    /** Who reads a catalog text. */
    enum class Surface { AGENT, CLI }

    /**
     * Catalog texts name other operations by their catalog name (`network.list`); each surface shows
     * the name it can call. Longest names first, and not followed by `.word`, so `network.history`
     * does not match inside `network.history.set`.
     */
    private val reference: Regex by lazy {
        Regex("""(?<![\w.])(${all.map { it.name }.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }})(?![\w-]|\.[a-z])""")
    }

    fun textFor(surface: Surface, text: String): String = reference.replace(text) { m ->
        val op = byName.getValue(m.value)
        when (surface) {
            Surface.AGENT -> op.toolName
            Surface.CLI -> "dta " + op.cliPath.joinToString(" ")
        }
    }
}

/** Feature 039: what a WebSocket message format rule takes (network.format.add and network.format.test). */
private val RULE_PARAMS = listOf(
                ParamSpec("urlPattern", ParamType.STRING, "Glob over the socket's URL; * is any run of characters (wss://api.example.test/live*).", required = true),
                ParamSpec("name", ParamType.STRING, "Shown as the messages' format (default custom)."),
                ParamSpec("pattern", ParamType.STRING, "Regex over the whole message with named groups kind, id, topic, payload, e.g. ^(?<id>\\d+)\\|(?<kind>\\w+)\\|(?<payload>.*)$ for 42|ORDER_UPDATE|{...}."),
                ParamSpec("kind", ParamType.STRING, "Field path of the kind in the JSON payload (or the whole message without a pattern), e.g. h.op."),
                ParamSpec("idPath", ParamType.STRING, "Field path of the request/message id, e.g. h.rid; a reply with the same id is paired with its request."),
                ParamSpec("topic", ParamType.STRING, "Field path of the topic or channel, e.g. h.ch[0]."),
                ParamSpec("payload", ParamType.STRING, "Field path of the payload, e.g. b."),
                ParamSpec("payloadFormat", ParamType.ENUM, "json (default) or text.", enumValues = listOf("json", "text")),
                ParamSpec("direction", ParamType.ENUM, "Only messages sent (out) or received (in).", enumValues = listOf("out", "in")),
            )
