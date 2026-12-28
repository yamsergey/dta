package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.protocol.network.WsState
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.present.Clock
import io.yamsergey.dta.present.Units
import io.yamsergey.dta.present.network.EntryRows
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.jsonObject
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.sidecar.link.NetworkApi
import java.util.TimeZone

/** The entry could not be read; the message says what and why. */
class EntryUnreadable(message: String) : Exception(message)

/** A name and a value as the screen lists them. */
data class Row(val name: String, val value: String)

/** One side of an exchange: its headers, and its body when it has one. A socket's request side is its handshake. */
data class Side(val headers: List<Row>, val body: BodyInfo?, val part: BodyPart?, val note: String? = null)

/** A socket message in the list: [arrow] says the direction. */
data class MessageRow(val id: String, val time: String, val arrow: String, val preview: String, val size: String, val body: BodyInfo, val entry: WsMessageEntry)

/** An entry as the three tabs show it: Overview, Request, Response (a socket: Overview, Handshake, Messages). */
data class EntryView(
    val entry: NetworkEntry,
    val detail: NetworkEntryDetail,
    val title: String,
    val subtitle: String,
    val isSocket: Boolean,
    val overview: List<Row>,
    /** What rules and scripts did, one line per script. */
    val interventions: List<String>,
    val request: Side,
    val response: Side?,
    val messages: List<MessageRow>,
    val messagesNote: String?,
    /** A socket message opened from its row: the page is the message itself. */
    val isMessage: Boolean = false,
    /** The message's connection (a link on the page) and how it reads: "WS /v2 · open". */
    val connectionId: String? = null,
    val connectionLabel: String? = null,
    /** The message's payload, read by [BodyView] as Formatted, Tree or Graph. */
    val messageBody: BodyInfo? = null,
    /** Messages of the connection the app has that are not loaded, before and after the ones listed. */
    val messagesBefore: Int = 0,
    val messagesAfter: Int = 0,
    /** The connection's messages, loaded or not. */
    val messagesTotal: Int = 0,
) {
    /** The note over the list when the rows drawn are [shown] of [messages]: it counts what is on screen. */
    fun noteFor(shown: IntRange): String? = EntryModel.messagesNote(messagesTotal, messages.size, messagesBefore, messagesAfter, shown)
}

/** Reads an entry through `network_entry` into what the screen shows (feature 081, US1). */
object EntryModel {
    /** Messages read at a time: a page is drawn, and a busy socket keeps thousands (a window read is one tenth of the whole). */
    const val MESSAGE_WINDOW = 100

    fun load(api: NetworkApi, id: String, zone: TimeZone = TimeZone.getDefault()): EntryView {
        val detail = try {
            api.entry(id, "end", MESSAGE_WINDOW)
        } catch (e: Exception) {
            throw EntryUnreadable("Couldn't read this request: ${e.message ?: e.javaClass.simpleName}")
        }
        val interventions = interventions(detail)
        return when (val e = detail.entry) {
            is HttpEntry -> http(e, detail, interventions, zone)
            is WsConnectionEntry -> socket(e, detail, interventions, zone)
            // A message row opens the message itself; its connection is a link on the page (one look at it for the name and state, no messages).
            is WsMessageEntry -> message(e, detail, interventions, runCatching { (api.entry(e.connectionId, null, 1).entry as? WsConnectionEntry) }.getOrNull(), zone)
            else -> throw EntryUnreadable("This kind of entry cannot be shown.")
        }
    }

    /** What rules and scripts did to the entry, as this read of it has them. */
    private fun interventions(detail: NetworkEntryDetail) = detail.entry.interventions.map { r ->
        (r.scriptName ?: r.scriptId) + ": " + (r.description ?: r.changed.joinToString(", ") { it.name.lowercase() }.ifEmpty { "ran" })
    }

    /** A socket not closed yet, or a request with no answer yet: what is on screen goes out of date. */
    fun stillGoing(view: EntryView): Boolean = when (val e = view.entry) {
        is WsConnectionEntry -> e.state == WsState.CONNECTING || e.state == WsState.OPEN
        is HttpEntry -> e.state == HttpState.PENDING
        else -> false
    }

    /**
     * Whether an open screen reads again after a read that showed [now] over [before]: while the entry is still going, and once
     * more for a connection that read saw close (what a rule did may arrive with the close or after it).
     */
    fun readsOn(before: EntryView?, now: EntryView): Boolean = stillGoing(now) || (now.isSocket && before != null && stillGoing(before))

    /** [view] read again: a connection with its latest messages, as many as are loaded; [around]: a message to read them around instead. */
    fun again(api: NetworkApi, view: EntryView, zone: TimeZone = TimeZone.getDefault(), around: String? = null): EntryView {
        if (!view.isSocket) return load(api, view.entry.id, zone)
        // Read back in history (later ones not loaded): the same window again, around its middle, not the latest.
        val at = around ?: view.messages.takeIf { view.messagesAfter > 0 }?.let { it[it.size / 2].id } ?: "end"
        val detail = api.entry(view.entry.id, at, view.messages.size.coerceIn(MESSAGE_WINDOW, NetworkEntryDetail.MAX_MESSAGES))
        return socket(detail.entry as WsConnectionEntry, detail, interventions(detail), zone)
    }

    /** The same connection with a wider window: around its first loaded message ([later]: its last), twice as many as it has now plus a page (the app answers up to 1000). */
    fun more(api: NetworkApi, view: EntryView, zone: TimeZone = TimeZone.getDefault(), later: Boolean = false): EntryView {
        val anchor = (if (later) view.messages.lastOrNull() else view.messages.firstOrNull()) ?: return view
        val limit = minOf(NetworkEntryDetail.MAX_MESSAGES, 2 * (view.messages.size + MESSAGE_WINDOW))
        val wider = try {
            api.entry(view.entry.id, anchor.id, limit)
        } catch (e: Exception) {
            throw EntryUnreadable("Couldn't read more messages: ${e.message ?: e.javaClass.simpleName}")
        }
        return socket(wider.entry as WsConnectionEntry, wider, interventions(wider), zone)
    }

    /** A socket message: direction, time, size and format (the app's rules for its URL), and where it came from. */
    private fun message(m: WsMessageEntry, detail: NetworkEntryDetail, interventions: List<String>, connection: WsConnectionEntry?, zone: TimeZone): EntryView {
        val row = EntryRows.of(DtaJson.encodeToJsonElement(NetworkEntry.serializer(), m).jsonObject, zone)
        val sent = m.direction == Direction.OUT
        val url = m.url ?: connection?.url
        val where = "WS " + (url?.substringAfter("://")?.substringAfter('/', "")?.let { "/$it" } ?: m.connectionId)
        val rows = buildList {
            add(Row("Direction", if (sent) "Sent" else "Received"))
            add(Row("Time", Clock.dateTime(m.timeMs, zone).substringBefore(' ') + " " + Clock.time(m.timeMs, zone)))
            add(Row("Size", Units.bytes(m.payload.storedBytes)))
            row.envelope?.let { env ->
                add(Row("Format", env.format))
                env.kind?.let { add(Row("Kind", it)) }
                env.topic?.let { add(Row("Topic", it)) }
                env.id?.let { add(Row("Id", it)) }
            }
            add(Row("Type", m.opcode.name.lowercase()))
            add(Row("Library", NetworkListModel.libraryName(m.library)))
        }
        return EntryView(
            entry = m, detail = detail, title = (if (sent) "↑ Sent" else "↓ Received"), subtitle = "${Clock.time(m.timeMs, zone)} · ${Units.bytes(m.payload.storedBytes)}", isSocket = false,
            overview = rows, interventions = interventions, request = Side(emptyList(), null, null), response = null, messages = emptyList(), messagesNote = null,
            isMessage = true, connectionId = m.connectionId, connectionLabel = where + (connection?.let { " · " + it.state.name.lowercase() } ?: ""), messageBody = m.payload,
        )
    }

    private fun http(e: HttpEntry, detail: NetworkEntryDetail, interventions: List<String>, zone: TimeZone): EntryView {
        val path = e.url.substringAfter("://").substringAfter('/', "").let { "/$it" }
        val rows = buildList {
            add(Row("URL", e.url))
            add(Row("Method", e.method))
            add(Row("Status", e.status?.toString() ?: e.state.name.lowercase().replace('_', ' ')))
            e.durationMs?.let { add(Row("Duration", Units.millis(it))) }
            e.protocol?.let { add(Row("Protocol", it)) }
            add(Row("Library", NetworkListModel.libraryName(e.library)))
            add(Row("Started", Clock.dateTime(e.timeMs, zone)))
            e.requestBody?.let { add(Row("Request body", describe(it))) }
            e.responseBody?.let { add(Row("Response body", describe(it))) }
            e.failure?.let { add(Row("Failure", io.yamsergey.dta.present.FailureText.readable(it))) }
        }
        val sub = listOfNotNull(e.status?.toString() ?: e.state.name.lowercase(), e.durationMs?.let(Units::millis), e.responseBody?.let { Units.bytes(it.storedBytes) }, NetworkListModel.libraryName(e.library)).joinToString(" · ")
        return EntryView(
            entry = e, detail = detail, title = "${e.method} $path", subtitle = sub, isSocket = false, overview = rows, interventions = interventions,
            request = Side(e.requestHeaders.orEmpty().map { Row(it.name, it.value) }, e.requestBody, BodyPart.REQUEST, e.appRequest?.let { "Changed by a script: this is what went on the wire." }),
            response = Side(e.responseHeaders.orEmpty().map { Row(it.name, it.value) }, e.responseBody, BodyPart.RESPONSE, e.appResponse?.let { "Changed by a script: this is what the app received." }),
            messages = emptyList(), messagesNote = null,
        )
    }

    private fun socket(e: WsConnectionEntry, detail: NetworkEntryDetail, interventions: List<String>, zone: TimeZone): EntryView {
        val messages = detail.messages.orEmpty().map { m ->
            MessageRow(m.id, Clock.time(m.timeMs, zone), if (m.direction == Direction.OUT) "↑" else "↓",
                m.payload.preview?.lineSequence()?.joinToString(" ") { it.trim() }?.take(200) ?: "binary", Units.bytes(m.payload.storedBytes), m.payload, m)
        }
        val before = detail.messagesBefore ?: 0
        val after = detail.messagesTruncated ?: 0
        // One count for the header, the Overview and the note: the connection's counter, which a live socket's answer can be past.
        val total = maxOf(e.messageCount, messages.size + before + after)
        val rows = buildList {
            add(Row("URL", e.url))
            add(Row("State", e.state.name.lowercase().replace('_', ' ')))
            e.openedAtMs?.let { add(Row("Opened", Clock.dateTime(it, zone))) }
            e.closedAtMs?.let { add(Row("Closed", Clock.dateTime(it, zone))) }
            e.closeCode?.let { add(Row("Close code", listOfNotNull(it.toString(), e.closeReason?.takeIf { r -> r.isNotBlank() }).joinToString(" "))) }
            add(Row("Messages", total.toString()))
            add(Row("Library", NetworkListModel.libraryName(e.library)))
            e.failure?.let { add(Row("Failure", io.yamsergey.dta.present.FailureText.readable(it))) }
        }
        return EntryView(
            entry = e, detail = detail, title = "WS " + e.url.substringAfter("://"), subtitle = "${e.state.name.lowercase()} · $total messages", isSocket = true,
            messagesBefore = before, messagesAfter = after, messagesTotal = total,
            overview = rows, interventions = interventions,
            request = Side(e.handshakeHeaders.orEmpty().map { Row(it.name, it.value) }, null, null), response = null, messages = messages, messagesNote = messagesNote(total, messages.size, before, after, messages.indices),
        )
    }

    /** How much of a connection's [total] messages is on screen: [shown] of the [loaded] ones, with [before] and [after] not loaded. */
    fun messagesNote(total: Int, loaded: Int, before: Int, after: Int, shown: IntRange): String? {
        val count = shown.count()
        val earlier = before + if (count == 0) 0 else shown.first
        val later = after + if (count == 0) 0 else loaded - 1 - shown.last
        return when {
            earlier > 0 && later > 0 -> "Showing $count of $total messages: $earlier earlier, $later later."
            earlier > 0 -> "Showing the last $count of $total messages."
            later > 0 -> "Showing the first $count of $total messages."
            count < total -> "Showing all $count the app kept, of $total messages."
            else -> null
        }
    }

    private fun describe(info: BodyInfo): String = listOfNotNull(info.contentType, Units.bytes(info.storedBytes), info.encoding?.takeIf { it != "identity" }).joinToString(" · ")
}
