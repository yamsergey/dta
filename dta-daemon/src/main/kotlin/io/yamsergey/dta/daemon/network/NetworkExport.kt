package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.present.network.Har
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.NetworkExportResult
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.Order
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.Base64

/**
 * `network.export` (feature 026): the entries a `network.list` query selects, all pages, as one
 * HAR file. Full entries and bodies come through the same paths as `network.entry` and
 * `network.body`, so redaction and archive scopes apply alike. A WebSocket connection carries
 * all its messages; messages listed without their connection bring it along.
 */
class NetworkExport(
    private val page: suspend (NetworkQuery) -> NetworkPage,
    private val entry: suspend (String) -> NetworkEntryDetail,
    /** Writes the body's decoded bytes to the file; throws when it cannot. Returns what redaction masked in it, when it redacts. */
    private val body: suspend (String, BodyPart, File) -> io.yamsergey.dta.protocol.network.RedactionInfo?,
    private val version: String,
    /** Feature 072: the file is redacted (the entries and bodies come redacted); it says so, and what was masked. */
    private val redacted: Boolean = false,
    private val pageSize: Int = NetworkQuery.MAX_LIMIT,
    /** D-179: the bodies are written here for a moment, under the DTA home; never java.io.tmpdir. */
    private val scratch: io.yamsergey.dta.client.DtaScratch = io.yamsergey.dta.client.DtaHome.resolve().scratch,
    private val files: io.yamsergey.dta.daemon.files.AnswerFile = io.yamsergey.dta.daemon.files.AnswerFile(),
) {
    suspend fun export(query: NetworkQuery, output: File): NetworkExportResult {
        val listed = mutableListOf<NetworkEntry>()
        var cursor: String? = null
        var saved: io.yamsergey.dta.protocol.network.SavedFiltersApplied? = null
        var scope: io.yamsergey.dta.protocol.network.HistoryScope? = null
        do {
            val p = page(query.copy(limit = pageSize, order = Order.OLDEST_FIRST, before = cursor))
            if (cursor == null) { saved = p.saved; scope = p.scope }
            listed += p.entries
            cursor = p.next
        } while (cursor != null && p.entries.isNotEmpty())

        val work = scratch.directory("export", "dta-export")
        var bodies = 0
        var omitted = 0
        var messages = 0
        var notExported = 0
        val masked = LinkedHashMap<Pair<String, String>, io.yamsergey.dta.protocol.network.MaskedLocation>()
        // D-110: an entry's list-form previews are masked in its detail but the file holds the bodies, not the previews: they are not listed.
        fun masks(info: io.yamsergey.dta.protocol.network.RedactionInfo?) =
            info?.masked?.filterNot { " preview " in it.place }?.forEach { masked.putIfAbsent(it.place to (it.fingerprint ?: ""), it) }
        suspend fun content(id: String, part: BodyPart, info: BodyInfo?): Har.Content? {
            info ?: return null
            val note = if (info.completeness == Completeness.COMPLETE) null else "${wire(info.completeness)}: ${info.completenessReason}"
            if (info.storedBytes == 0L && info.completeness != Completeness.COMPLETE) {
                omitted++
                return Har.Content(info.contentType, 0, null, comment = "body not stored ($note)")
            }
            return try {
                val file = File(work, "${id.replace(Regex("[^A-Za-z0-9]"), "_")}-${part.name}")
                masks(body(id, part, file))
                val bytes = file.readBytes().also { file.delete() }
                bodies++
                if (info.binary) Har.Content(info.contentType, bytes.size.toLong(), Base64.getEncoder().encodeToString(bytes), base64 = true, comment = note)
                else Har.Content(info.contentType, bytes.size.toLong(), String(bytes, Charsets.UTF_8), comment = note)
            } catch (e: Exception) {
                omitted++
                Har.Content(info.contentType, 0, null, comment = "body not exported: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        val out = mutableListOf<Pair<Long, JsonObject>>()
        val sockets = linkedSetOf<String>()
        try {
            for (e in listed) {
                when (e) {
                    is HttpEntry -> {
                        val detail = entry(e.id).also { masks(it.redaction) }
                        val full = detail.entry as? HttpEntry ?: e
                        out += full.timeMs to Har.http(full, content(full.id, BodyPart.REQUEST, full.requestBody), content(full.id, BodyPart.RESPONSE, full.responseBody))
                    }
                    is WsConnectionEntry -> sockets += e.id
                    is WsMessageEntry -> sockets += e.connectionId
                    else -> Unit
                }
            }
            for (id in sockets) {
                val detail = runCatching { entry(id) }.getOrNull()?.also { masks(it.redaction) } ?: continue
                val socket = detail.entry as? WsConnectionEntry ?: continue
                val carried = detail.messages.orEmpty().map { m -> m to content(m.id, BodyPart.MESSAGE, m.payload) }
                messages += carried.size
                notExported += detail.messagesTruncated ?: 0
                out += socket.timeMs to Har.webSocket(socket, carried)
            }
        } finally {
            work.deleteRecursively()
        }

        val har = DtaJson.encodeToString(JsonObject.serializer(), Har.document(out.sortedBy { it.first }.map { it.second }, version, Har.Redaction(redacted, masked.values.take(MAX_MASKED).toList(), (masked.size - MAX_MASKED).coerceAtLeast(0))))
        val written = files.write(output.path, "network.export", "har", har.toByteArray(Charsets.UTF_8))
        return NetworkExportResult(written.path, sizeBytes = written.sizeBytes, sha256 = written.sha256, entries = out.size, webSocketMessages = messages, bodies = bodies, bodiesOmitted = omitted, messagesNotExported = notExported, saved = saved, scope = scope,
            redaction = if (redacted) io.yamsergey.dta.protocol.network.RedactionInfo(masked = masked.values.take(MAX_MASKED).toList()) else null)
    }

    companion object {
        /** Masked locations listed in the file; the rest are counted. */
        const val MAX_MASKED = 10_000
    }

    private fun wire(c: Completeness) = c.name.lowercase().replace('_', '-')
}
