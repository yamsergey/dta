package io.yamsergey.dta.present.network

import io.yamsergey.dta.present.Statement
import io.yamsergey.dta.present.Statements
import io.yamsergey.dta.present.Units
import kotlinx.serialization.json.JsonObject
import java.time.ZoneId

/** Which side of a scripted entry is shown: what went over the wire, or what the app saw. */
enum class Side { WIRE, APP }

data class Field(val label: String, val value: String)

/** A body to open in the body viewer: its part (`response`, `app-response`, …) and summary. */
data class BodyRef(val part: String, val info: JsonObject)

data class Section(val title: String, val headers: List<Pair<String, String>>, val body: BodyRef?)

/** One stack frame as a JVM stack prints it: `(File.kt:12)`, `(File.kt)`, or `(Unknown Source)`. */
object FrameText {
    fun of(className: String?, method: String?, file: String?, line: Int?): String =
        "$className.$method(${file?.let { f -> line?.let { "$f:$it" } ?: f } ?: "Unknown Source"})"
}

/** A frame of the initiator: its printed [text] and where it points, for navigation. */
data class FrameLine(
    val text: String,
    val app: Boolean,
    val first: Boolean,
    val className: String = "",
    val method: String = "",
    val file: String? = null,
    val line: Int? = null,
)

/** Another entry this one names (feature 025): a message's connection. */
data class EntryLink(val id: String, val label: String)

data class InitiatorView(val header: String, val frames: List<FrameLine>, val missing: String?, val truncated: Int?)

/** [description] is the script's own words for what it did; [summary] is what DTA recorded. */
data class InterventionView(val summary: String, val hasAppSide: Boolean, val mocked: Boolean, val dropped: Boolean, val error: String?, val description: String? = null, val scriptId: String? = null, val scriptName: String? = null, val rule: Boolean = false, val closedConnection: Boolean = false) {
    /** D-024: the detail's line — "✎ Changed by script auth.js: <what it did>. The original is kept." — [name] as the plugin knows the script. */
    fun sentence(name: String?): String {
        val what = (description ?: summary).trimEnd('.')
        val by = name ?: scriptName ?: scriptId
        return "✎ Changed by script${by?.let { " $it" } ?: ""}: $what." + if (hasAppSide) " The original is kept." else ""
    }

    companion object {
        /** The view of one of an entry's `interventions` objects; [hasAppSide]: the entry keeps what the app saw too. */
        fun of(i: JsonObject, hasAppSide: Boolean): InterventionView {
            val changed = i.arr("changed").joinToString(", ") { c -> c.text }
            return InterventionView(
                summary = listOfNotNull(changed.takeIf { c -> c.isNotEmpty() }?.let { c -> "changed $c" }, i.long("delayMs")?.let { d -> "delayed $d ms" },
                    if (i.bool("mocked")) "answered by the script" else null, if (i.bool("dropped")) "dropped" else null, if (i.bool("closedConnection")) "connection cut" else null).joinToString(" · ").ifEmpty { "ran, changed nothing" },
                hasAppSide = hasAppSide, mocked = i.bool("mocked"), dropped = i.bool("dropped"), error = i.str("error"), description = i.str("description"), scriptId = i.str("scriptId"),
                scriptName = i.str("scriptName"), rule = i.bool("rule"), closedConnection = i.bool("closedConnection"),
            )
        }
    }
}

/**
 * One entry in full (information.md "Network entry"): summary, script intervention with the
 * wire/app switch, request, response, initiator with the first app frame marked, and a
 * connection's messages.
 */
data class EntryDetail(
    val summary: List<Field>,
    val statements: List<Statement>,
    /** One view per script that acted on the entry, in list order. */
    val interventions: List<InterventionView>,
    val side: Side,
    val request: Section?,
    val response: Section?,
    val initiator: InitiatorView?,
    val messages: List<EntryRow>,
    val messagesMore: String?,
    val sections: List<String>,
    /** A WebSocket message's connection, to jump to (025). */
    val connection: EntryLink? = null,
    /** Feature 041: how the app's format rules read a connection's messages (the daemon's). */
    val formatUse: List<io.yamsergey.dta.protocol.network.FormatUse> = emptyList(),
    /** D-023: how a socket ended when it failed ("✕ failed at … after 62.0 s: java.io.EOFException"); null otherwise. */
    val ending: String? = null,
    /** D-023: the Messages tab's title, with the socket's message count. */
    val messagesTitle: String = "Messages",
) {
    companion object {
        /** From a `network.entry` result. */
        fun of(detail: JsonObject, side: Side = Side.WIRE, zone: ZoneId = ZoneId.systemDefault()): EntryDetail {
            val e = detail.obj("entry") ?: JsonObject(emptyMap())
            val type = e.str("type")
            val app = side == Side.APP
            val summary = buildList {
                when (type) {
                    "http" -> {
                        add(Field("Request", "${e.str("method")} ${e.str("url")}"))
                        e.long("status")?.let { add(Field("Status", "$it")) }
                        failure(e)?.let { add(Field("Failure", it)) }
                    }
                    "ws-connection" -> {
                        add(Field("Connection", e.str("url") ?: ""))
                        add(Field("State", listOfNotNull(e.str("state"), e.long("closeCode")?.let { "code $it" }, e.str("closeReason")).joinToString(" · ")))
                        failure(e)?.let { add(Field("Failure", it)) }
                    }
                    else -> add(Field("Message", "${e.str("direction")} ${e.str("opcode")}"))
                }
                add(Field("Started", EntryRows.of(e, java.util.TimeZone.getTimeZone(zone)).time))
                if (type == "ws-connection") {
                    socketEnd(e, zone)?.let { (at, after) -> add(Field("Ended", "$at · $after")) }
                    add(Field("Messages", socketMessages(e, detail)))
                }
                e.long("durationMs")?.let { add(Field("Duration", Units.millis(it))) }
                add(Field("Library", listOfNotNull(e.str("library"), e.str("protocol")).joinToString(" · ")))
            }
            val hasAppSide = e["appRequest"] != null || e["appResponse"] != null || e["appPayload"] != null
            val interventions = e.arr("interventions").map { InterventionView.of(it.o, hasAppSide) }
            val appRequest = e.obj("appRequest").takeIf { app }
            val appResponse = e.obj("appResponse").takeIf { app }
            val request = when (type) {
                "http" -> section("Request", appRequest?.arr("headers") ?: e.arr("requestHeaders"), (appRequest?.obj("body") ?: e.obj("requestBody")))
                "ws-connection" -> section("Handshake", e.arr("handshakeHeaders"), null)
                else -> section("Message", kotlinx.serialization.json.JsonArray(emptyList()), (e.obj("appPayload").takeIf { app } ?: e.obj("payload")))
            }
            val response = if (type == "http") section("Response", appResponse?.arr("headers") ?: e.arr("responseHeaders"), appResponse?.obj("body") ?: e.obj("responseBody")) else null
            val initiator = e.obj("initiator")?.let { init ->
                val first = init.long("firstAppFrame")?.toInt()
                InitiatorView(
                    header = "${init.str("thread")} · ${init.str("site")}",
                    frames = init.arr("frames").mapIndexed { index, f ->
                        val frame = f.o
                        FrameLine(
                            FrameText.of(frame.str("className"), frame.str("method"), frame.str("file"), frame.long("line")?.toInt()), frame.bool("app"), index == first,
                            className = frame.str("className") ?: "", method = frame.str("method") ?: "", file = frame.str("file"), line = frame.long("line")?.toInt(),
                        )
                    },
                    missing = init.str("missing"),
                    truncated = init.long("truncatedFrames")?.toInt(),
                )
            }
            val messages = detail.arr("messages").map { EntryRows.of(it.o, java.util.TimeZone.getTimeZone(zone)) }
            return EntryDetail(
                summary = summary,
                statements = Statements.forEntryDetail(detail),
                interventions = interventions,
                side = side,
                request = request,
                response = response,
                initiator = initiator,
                messages = messages,
                messagesMore = detail.long("messagesTruncated")?.takeIf { it > 0 }?.let { "$it more message${if (it == 1L) "" else "s"} not shown" },
                sections = listOfNotNull(
                    "Summary", interventions.firstOrNull()?.let { "Script" }, request?.title, response?.title, initiator?.let { "Initiator" },
                    if (type == "ws-connection") "Messages" else null,
                ),
                connection = if (type == "ws-message") e.str("connectionId")?.let { EntryLink(it, e.str("url") ?: "connection $it") } else null,
                ending = if (type == "ws-connection" && e.str("state") == "failed") socketEnd(e, zone)?.let { (at, after) ->
                    "${io.yamsergey.dta.present.StatementKind.FAILED.glyph} failed at $at after $after" + (failure(e)?.let { f -> ": $f" } ?: "")
                } else null,
                messagesTitle = if (type == "ws-connection") "Messages · ${e.long("messageCount") ?: messages.size}" else "Messages",
                formatUse = detail.arr("formatUse").mapNotNull {
                    runCatching { io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.FormatUse.serializer(), it) }.getOrNull()
                },
            )
        }

        private val CLOCK = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

        /** A socket's failure as the library said it; an exception without a message is its class alone (not "…: null"). */
        private fun failure(e: JsonObject): String? = e.str("failure")?.let(io.yamsergey.dta.present.FailureText::readable)

        /** D-023: when a socket ended and how long it had lived (from its start); null while it lives. */
        private fun socketEnd(e: JsonObject, zone: ZoneId): Pair<String, String>? {
            val closed = e.long("closedAtMs") ?: return null
            val start = e.long("timeMs") ?: e.long("openedAtMs") ?: return null
            return CLOCK.withZone(zone).format(java.time.Instant.ofEpochMilli(closed)) to Units.millis(closed - start)
        }

        /** D-023: "33 · ↑1 ↓32" when the detail holds every message, the count alone otherwise. */
        private fun socketMessages(e: JsonObject, detail: JsonObject): String {
            val messages = detail.arr("messages").map { it.o }
            val count = e.long("messageCount") ?: messages.size.toLong()
            val all = (detail.long("messagesTruncated") ?: 0) == 0L && messages.size.toLong() == count
            if (!all || messages.isEmpty()) return "$count"
            val out = messages.count { it.str("direction") == "out" }
            return "$count · ↑$out ↓${messages.size - out}"
        }

        private fun section(title: String, headers: kotlinx.serialization.json.JsonArray, body: JsonObject?): Section? {
            if (headers.isEmpty() && body == null) return null
            return Section(title, headers.map { it.o.str("name").orEmpty() to it.o.str("value").orEmpty() }, body?.let { BodyRef(it.str("part") ?: "", it) })
        }
    }
}
