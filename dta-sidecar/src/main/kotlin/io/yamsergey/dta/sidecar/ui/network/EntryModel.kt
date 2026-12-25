package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.present.Clock
import io.yamsergey.dta.present.Units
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
    /** The tab to open on: Messages when a message row was opened. */
    val initialTab: Int = 0,
    /** The message a message row pointed at, when it is among [messages]. */
    val focusMessageId: String? = null,
    /** Why there is no message in focus although one was asked for. */
    val focusNote: String? = null,
)

/** Reads an entry through `network_entry` into what the screen shows (feature 081, US1). */
object EntryModel {
    /** A socket's Messages tab. */
    const val MESSAGES_TAB = 2

    fun load(api: NetworkApi, id: String, zone: TimeZone = TimeZone.getDefault()): EntryView {
        val detail = try {
            api.entry(id)
        } catch (e: Exception) {
            throw EntryUnreadable("Couldn't read this request: ${e.message ?: e.javaClass.simpleName}")
        }
        val interventions = detail.entry.interventions.map { r -> (r.scriptName ?: r.scriptId) + ": " + (r.description ?: r.changed.joinToString(", ") { it.name.lowercase() }.ifEmpty { "ran" }) }
        return when (val e = detail.entry) {
            is HttpEntry -> http(e, detail, interventions, zone)
            is WsConnectionEntry -> socket(e, detail, interventions, zone)
            // A message row opens its connection, on Messages, at that message.
            is WsMessageEntry -> {
                val view = load(api, e.connectionId, zone)
                val listed = view.messages.any { it.id == e.id }
                view.copy(
                    initialTab = MESSAGES_TAB,
                    focusMessageId = e.id.takeIf { listed },
                    focusNote = if (listed) null else "This message isn't among the messages listed for its connection (the app answers with the first ${NetworkEntryDetail.MAX_MESSAGES}).",
                )
            }
            else -> throw EntryUnreadable("This kind of entry cannot be shown.")
        }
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
            e.failure?.let { add(Row("Failure", it)) }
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
        val rows = buildList {
            add(Row("URL", e.url))
            add(Row("State", e.state.name.lowercase().replace('_', ' ')))
            e.openedAtMs?.let { add(Row("Opened", Clock.dateTime(it, zone))) }
            e.closedAtMs?.let { add(Row("Closed", Clock.dateTime(it, zone))) }
            e.closeCode?.let { add(Row("Close code", listOfNotNull(it.toString(), e.closeReason?.takeIf { r -> r.isNotBlank() }).joinToString(" "))) }
            add(Row("Messages", e.messageCount.toString()))
            add(Row("Library", NetworkListModel.libraryName(e.library)))
            e.failure?.let { add(Row("Failure", it)) }
        }
        val messages = detail.messages.orEmpty().map { m ->
            MessageRow(m.id, Clock.time(m.timeMs, zone), if (m.direction == Direction.OUT) "↑" else "↓",
                m.payload.preview?.lineSequence()?.joinToString(" ") { it.trim() }?.take(200) ?: "binary", Units.bytes(m.payload.storedBytes), m.payload, m)
        }
        val left = detail.messagesTruncated
        val note = left?.takeIf { it > 0 }?.let { "$it more ${if (it == 1) "message isn't" else "messages aren't"} listed: the app keeps the first ${NetworkEntryDetail.MAX_MESSAGES} of a connection's messages in its answer." }
        return EntryView(
            entry = e, detail = detail, title = "WS " + e.url.substringAfter("://"), subtitle = "${e.state.name.lowercase()} · ${e.messageCount} messages", isSocket = true,
            overview = rows, interventions = interventions,
            request = Side(e.handshakeHeaders.orEmpty().map { Row(it.name, it.value) }, null, null), response = null, messages = messages, messagesNote = note,
        )
    }

    private fun describe(info: BodyInfo): String = listOfNotNull(info.contentType, Units.bytes(info.storedBytes), info.encoding?.takeIf { it != "identity" }).joinToString(" · ")
}
