package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.present.Units
import io.yamsergey.dta.present.network.EntryCopy
import io.yamsergey.dta.present.network.Har
import io.yamsergey.dta.protocol.network.BodyCodec
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.EntryKind
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.MaskedLocation
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkFilter
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.Order
import io.yamsergey.dta.protocol.network.Redactor
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.sidecar.link.NetworkApi
import io.yamsergey.dta.sidecar.settings.SidecarSettings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.TimeZone
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** What Share made: the [text] (or file) and how many places [masked] hid a secret in it. */
class Shared(val text: String, val masked: Int)

/** What a HAR made now would hold: its [requests] (HTTP and sockets) and what their bodies and messages weigh. */
class HarSize(val requests: Int, val bodies: Long)

/** The HAR of the run, written to [file]; [summary] says how much it holds and how big it is. */
class HarShare(
    val file: File,
    val entries: Int,
    val messages: Int,
    val bodies: Int,
    val bodiesOmitted: Int,
    val sizeBytes: Long,
    val masked: Int,
    val redacted: Boolean,
    /** What the file does not hold and how to get it, or null. */
    val leftOut: String? = null,
) {
    val summary: String get() = listOfNotNull("${Units.count(entries, "request")} · ${Units.bytes(sizeBytes)}", leftOut).joinToString(" · ")
}

/**
 * Share (feature 081, FR-013): cURL, the request and response as text, and the HAR of the run. What is shared
 * is as it was sent; when the person turns masking on, secrets are found by the same rules as in answers to agents
 * ([Redactor]) and their masks say the length only (the phone has no fingerprint key in common with the computer).
 * Every result says how many places were masked. Files go under [dir], which the share sheet reads through the
 * sidecar's own provider.
 */
class ShareModel(
    private val api: NetworkApi,
    private val settings: SidecarSettings,
    private val version: String,
    private val dir: File,
    private val zone: TimeZone = TimeZone.getDefault(),
) {
    private val mask: Boolean get() = settings.maskSecretsInShare

    fun curl(view: EntryView, requestBody: String?): Shared = Redactor.withoutFingerprints { curlOf(view, requestBody) }

    private fun curlOf(view: EntryView, requestBody: String?): Shared {
        val e = view.entry as? HttpEntry ?: return Shared("Only an HTTP request has a cURL command.", 0)
        val places = ArrayList<MaskedLocation>()
        val shown = secured(e, places)
        val body = requestBody?.let { body(it, e.requestBody?.contentType, "request body", places) }
        return Shared(EntryCopy.curl(json(shown), body), places.size)
    }

    /** The first line of what [curl] would share, for the sheet's row: masked whenever that is. */
    fun curlPreview(view: EntryView): String {
        val e = view.entry as? HttpEntry ?: return ""
        // Only whether there is a body matters to the first line (it names the method then).
        return curl(view, "".takeIf { e.requestBody != null }).text.lineSequence().first().removeSuffix(" \\")
    }

    /** What [curlPreview]'s one line leaves out of the command: its other lines and the body, or null when it is all there. */
    fun curlLeftOut(view: EntryView): String? {
        val e = view.entry as? HttpEntry ?: return null
        val lines = curl(view, null).text.split(" \\\n").size - 1
        val body = e.requestBody?.let { "body ${Units.bytes(it.storedBytes)}" }
        return listOfNotNull(lines.takeIf { it > 0 }?.let { "+" + Units.count(it, "more line") }, body).joinToString(" · ").ifEmpty { null }
    }

    fun text(view: EntryView, requestBody: String?, responseBody: String?): Shared = Redactor.withoutFingerprints { textOf(view, requestBody, responseBody) }

    private fun textOf(view: EntryView, requestBody: String?, responseBody: String?): Shared {
        val e = view.entry as? HttpEntry ?: return Shared(view.overview.joinToString("\n") { "${it.name}: ${it.value}" }, 0)
        val places = ArrayList<MaskedLocation>()
        val shown = secured(e, places)
        val blocks = ArrayList<String>()
        blocks += (listOf("${shown.method} ${shown.url}") + shown.requestHeaders.orEmpty().map { "${it.name}: ${it.value}" }).joinToString("\n")
        if (requestBody != null) blocks += body(requestBody, e.requestBody?.contentType, "request body", places)
        else if (e.requestBody != null) blocks += "(request body is not text)"
        blocks += (listOf(shown.status?.toString() ?: shown.state.name.lowercase()) + shown.responseHeaders.orEmpty().map { "${it.name}: ${it.value}" }).joinToString("\n")
        if (responseBody != null) blocks += body(responseBody, e.responseBody?.contentType, "response body", places)
        else if (e.responseBody != null) blocks += "(response body is not text)"
        return Shared(blocks.joinToString("\n\n"), places.size)
    }

    /** The HAR's count and size before it is made, both from one reading of the list: what an export tapped now writes. */
    fun harSize(): HarSize {
        var requests = 0
        var bytes = 0L
        var cursor: String? = null
        do {
            val page = api.list(NetworkQuery(filter = NetworkFilter(kinds = listOf(EntryKind.HTTP, EntryKind.WS_CONNECTION, EntryKind.WS_MESSAGE), runs = io.yamsergey.dta.protocol.network.RunScope.CURRENT), limit = NetworkQuery.MAX_LIMIT, before = cursor))
            page.entries.forEach { e ->
                if (e !is WsMessageEntry) requests++
                bytes += when (e) {
                    is HttpEntry -> (e.requestBody?.storedBytes ?: 0) + (e.responseBody?.storedBytes ?: 0)
                    is WsMessageEntry -> e.payload.storedBytes
                    else -> 0
                }
            }
            cursor = page.next
        } while (cursor != null)
        return HarSize(requests, bytes)
    }

    /** Every request and socket of the run, oldest first, with bodies, as a HAR file under [dir]. */
    fun har(): HarShare = Redactor.withoutFingerprints { harOfRun() }

    @OptIn(ExperimentalEncodingApi::class)
    private fun harOfRun(): HarShare {
        // D-409: the ids only; each entry and its bodies are read, written and let go. A connection is kept: there are few.
        val listed = ArrayList<Pair<Long, String>>()
        val connections = HashMap<String, WsConnectionEntry>()
        walk(listOf(EntryKind.HTTP, EntryKind.WS_CONNECTION)) { e ->
            listed += e.timeMs to e.id
            if (e is WsConnectionEntry) connections[e.id] = e
        }

        val masked = LinkedHashMap<Pair<String, String>, MaskedLocation>()
        var bodies = 0
        var omitted = 0
        var messages = 0
        fun note(places: List<MaskedLocation>) = places.forEach { masked.putIfAbsent(it.place to (it.length?.toString() ?: ""), it) }

        fun content(id: String, part: BodyPart, info: BodyInfo?, place: String): Har.Content? {
            info ?: return null
            val gap = if (info.completeness == Completeness.COMPLETE) null else "${info.completeness.name.lowercase().replace('_', '-')}: ${info.completenessReason}"
            if (info.storedBytes == 0L && info.completeness != Completeness.COMPLETE) {
                omitted++
                return Har.leftOut(info, "body not stored ($gap)")
            }
            return try {
                // D-419: what the entry already holds whole is not asked for again: each read walked the app's journal.
                val raw = info.wholeText()?.toByteArray(Charsets.UTF_8) ?: readAll(id, part, info)
                val decoded = BodyCodec.decode(raw, info.encoding).bytes
                bodies++
                if (info.binary || BodyCodec.isBinary(info.contentType, decoded.copyOf(minOf(decoded.size, 512)))) {
                    Har.Content(info.contentType, decoded.size.toLong(), Base64.encode(decoded), base64 = true,
                        comment = listOfNotNull(gap, if (mask) "binary body: not inspected for secrets" else null).joinToString("; ").ifEmpty { null })
                } else {
                    val text = String(decoded, Charsets.UTF_8)
                    val shown = if (mask) Redactor.body(text, info.contentType, place).also { note(it.masked) }.text ?: "[withheld]" else text
                    Har.Content(info.contentType, decoded.size.toLong(), shown, comment = gap)
                }
            } catch (e: Exception) {
                omitted++
                Har.leftOut(info, "body not exported: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        dir.mkdirs()
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > DAY }?.forEach { it.delete() }
        // The entries first, one at a time; what the file says before them (the masked places) is known only after.
        val part = File(dir, "dta-${System.currentTimeMillis()}.har.part")
        var written = 0
        fun write(entry: JsonObject, to: java.io.Writer) {
            if (written++ > 0) to.write(",")
            to.write(DtaJson.encodeToString(JsonObject.serializer(), entry))
            to.flush()
        }
        // Every message of the run's connections (D-419: a connection's entry lists only its first ones), each to its
        // connection's file as it is read.
        val carried = HashMap<String, File>()
        var notRead = 0
        try {
        if (connections.isNotEmpty()) walk(listOf(EntryKind.WS_MESSAGE)) { e ->
            val m = e as? WsMessageEntry ?: return@walk
            if (m.connectionId !in connections) return@walk
            val file = carried.getOrPut(m.connectionId) { File(dir, "${part.name}.${carried.size}") }
            val text = DtaJson.encodeToString(JsonObject.serializer(), Har.message(m, content(m.id, BodyPart.MESSAGE, m.payload, "entry ${m.id} message")))
            file.appendText(if (file.length() > 0) ",$text" else text)
            messages++
        }
        part.bufferedWriter().use { to ->
        for ((timeMs, id) in listed.sortedBy { it.first }) {
            val connection = connections[id]
            if (connection != null) {
                // The entry read by itself says more than its row; its messages are not wanted again.
                val e = runCatching { api.entry(id, null, 1).entry as? WsConnectionEntry }.getOrNull() ?: connection
                val places = ArrayList<MaskedLocation>()
                val shown = if (mask) Redactor.entry(e).let { (r, info) -> places += info.masked; r as WsConnectionEntry } else e
                note(places)
                val (head, tail) = Har.webSocketAround(shown)
                if (written++ > 0) to.write(",")
                to.write(head)
                carried[id]?.reader()?.use { it.copyTo(to) }
                to.write(tail)
                to.flush()
                continue
            }
            val detail = runCatching { api.entry(id) }.getOrNull()
            val e = detail?.entry as? HttpEntry
            if (e == null) { notRead++; continue }
            val places = ArrayList<MaskedLocation>()
            val shown = secured(e, places).also { note(places) }
            write(Har.http(shown, content(e.id, BodyPart.REQUEST, e.requestBody, "entry ${e.id} request body"), content(e.id, BodyPart.RESPONSE, e.responseBody, "entry ${e.id} response body")), to)
        }
        }
        val listedMasks = masked.values.take(MAX_MASKED)
        val document = Har.document(emptyList(), version, Har.Redaction(mask, listedMasks, (masked.size - MAX_MASKED).coerceAtLeast(0), fingerprints = false), note = leftOut(notRead))
        val frame = DtaJson.encodeToString(JsonObject.serializer(), document)
        val at = frame.lastIndexOf(EMPTY_ENTRIES) + EMPTY_ENTRIES.length - 1
        val file = File(dir, part.name.removeSuffix(".part"))
        file.outputStream().use { to ->
            to.write(frame.substring(0, at).toByteArray(Charsets.UTF_8))
            part.inputStream().use { it.copyTo(to) }
            to.write(frame.substring(at).toByteArray(Charsets.UTF_8))
        }
        return HarShare(file, written, messages, bodies, omitted, file.length(), masked.size, mask, leftOut(notRead))
        } finally {
            part.delete()
            carried.values.forEach { it.delete() }
        }
    }

    private fun leftOut(notRead: Int): String? =
        if (notRead == 0) null else "${Units.count(notRead, "request")} could not be read and ${if (notRead == 1) "is" else "are"} not in it; share again to include ${if (notRead == 1) "it" else "them"}"

    /** The current run's entries of [kinds], oldest first, a page at a time. */
    private fun walk(kinds: List<EntryKind>, each: (io.yamsergey.dta.protocol.network.NetworkEntry) -> Unit) {
        var cursor: String? = null
        do {
            val page = api.list(NetworkQuery(filter = NetworkFilter(kinds = kinds, runs = io.yamsergey.dta.protocol.network.RunScope.CURRENT), limit = NetworkQuery.MAX_LIMIT, order = Order.OLDEST_FIRST, before = cursor))
            page.entries.forEach(each)
            cursor = page.next
        } while (cursor != null)
    }

    private fun readAll(id: String, part: BodyPart, info: BodyInfo): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var offset = 0L
        while (true) {
            val chunk = api.bodyRange(id, part, offset, PAGE)
            out.write(chunk.bytes)
            offset += chunk.bytes.size
            if (chunk.bytes.isEmpty() || offset >= chunk.totalBytes) break
            if (offset > MAX_BODY) throw IllegalStateException("larger than ${Units.bytes(MAX_BODY)}: ${Units.bytes(chunk.totalBytes - offset)} left out")
        }
        return out.toByteArray()
    }

    /** [e] with its URL and headers masked when masking is on; the places go to [places]. */
    private fun secured(e: HttpEntry, places: MutableList<MaskedLocation>): HttpEntry {
        if (!mask) return e
        val (redacted, info) = Redactor.entry(e)
        places += info.masked
        return redacted as HttpEntry
    }

    private fun body(text: String, contentType: String?, place: String, places: MutableList<MaskedLocation>): String {
        if (!mask) return text
        val r = Redactor.body(text, contentType, place)
        places += r.masked
        return r.text ?: "[withheld: ${r.withheld}]"
    }

    private fun json(e: HttpEntry): JsonObject = DtaJson.encodeToJsonElement(NetworkEntry.serializer(), e).jsonObject

    companion object {
        /** The share sheet's HAR row: once read, how many requests the run holds and what their bodies weigh. */
        fun harLine(size: HarSize?): String =
            listOfNotNull(size?.let { Units.count(it.requests, "request") }, size?.let { "bodies ${Units.bytes(it.bodies)}" }, "opens in browser DevTools").joinToString(" · ")

        const val EMPTY_ENTRIES = "\"entries\":[]"
        const val MAX_MASKED = 10_000
        private const val PAGE = 256L * 1024
        private const val MAX_BODY = 8L * 1024 * 1024
        private const val DAY = 24L * 3_600_000
    }
}
