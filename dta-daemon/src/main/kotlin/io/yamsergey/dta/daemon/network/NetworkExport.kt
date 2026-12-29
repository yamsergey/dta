package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.server.RequestProgress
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
    private val catchUp: suspend (NetworkQuery) -> Long? = { null },
) {
    /**
     * D-418: the file is made piece by piece: each entry and each message is read, written to a file under the DTA home and
     * let go, so a history of any size needs no more memory, and every piece done is said to whoever waits.
     */
    suspend fun export(query: NetworkQuery, output: File): NetworkExportResult {
        val progress = kotlin.coroutines.coroutineContext[RequestProgress]
        fun done() { progress?.made?.invoke() }
        // A daemon that has just started is still reading the device's history: the file is made of all of it.
        val behind = catchUp(query)
        var saved: io.yamsergey.dta.protocol.network.SavedFiltersApplied? = null
        var scope: io.yamsergey.dta.protocol.network.HistoryScope? = null
        var bodies = 0
        var omitted = 0
        var messages = 0
        var notExported = 0
        val masked = LinkedHashMap<Pair<String, String>, io.yamsergey.dta.protocol.network.MaskedLocation>()
        // D-110: an entry's list-form previews are masked in its detail but the file holds the bodies, not the previews: they are not listed.
        fun masks(info: io.yamsergey.dta.protocol.network.RedactionInfo?) =
            info?.masked?.filterNot { " preview " in it.place }?.forEach { masked.putIfAbsent(it.place to (it.fingerprint ?: ""), it) }

        val work = scratch.directory("export", "dta-export")
        suspend fun content(id: String, part: BodyPart, info: BodyInfo?): Har.Content? {
            info ?: return null
            val note = if (info.completeness == Completeness.COMPLETE) null else "${wire(info.completeness)}: ${info.completenessReason}"
            if (info.storedBytes == 0L && info.completeness != Completeness.COMPLETE) {
                omitted++
                return Har.leftOut(info, "body not stored ($note)")
            }
            // A message its row already holds whole is not asked for again (D-418): that was a request to the app for each. In a
            // redacted export the row is redacted as `network.list` shows it; a changed one no longer counts as whole, and one
            // that says it masked is read and redacted as a body.
            if (part == BodyPart.MESSAGE) info.wholeText()?.takeUnless { redacted && "[redacted" in it }?.let { bodies++; return Har.Content(info.contentType, info.storedBytes, it) }
            return try {
                val file = File(work, "${id.replace(Regex("[^A-Za-z0-9]"), "_")}-${part.name}")
                masks(body(id, part, file))
                val bytes = file.readBytes().also { file.delete() }
                bodies++
                if (info.binary) Har.Content(info.contentType, bytes.size.toLong(), Base64.getEncoder().encodeToString(bytes), base64 = true, comment = note)
                else Har.Content(info.contentType, bytes.size.toLong(), String(bytes, Charsets.UTF_8), comment = note)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                omitted++
                Har.leftOut(info, "body not exported: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        suspend fun walk(of: NetworkQuery, each: suspend (NetworkEntry) -> Unit) {
            var cursor: String? = null
            do {
                val p = page(of.copy(limit = pageSize, order = Order.OLDEST_FIRST, before = cursor))
                if (cursor == null && of === query) { saved = p.saved; scope = p.scope }
                p.entries.forEach { each(it) }
                done()
                cursor = p.next
            } while (cursor != null && p.entries.isNotEmpty())
        }

        /** An entry of the file: [length] bytes at [from] of the entries written so far, or a connection around its messages. */
        class Piece(val timeMs: Long, val from: Long = 0, val length: Long = 0, val head: String? = null, val messages: File? = null, val tail: String? = null)
        val pieces = ArrayList<Piece>()
        val spill = File(work, "entries")
        val sockets = linkedMapOf<String, File>()
        val carried = HashMap<String, Int>()
        try {
            var written = 0L
            spill.outputStream().buffered().use { to ->
                walk(query) { e ->
                    when (e) {
                        is HttpEntry -> {
                            val detail = entry(e.id).also { masks(it.redaction) }
                            val full = detail.entry as? HttpEntry ?: e
                            val bytes = encode(Har.http(full, content(full.id, BodyPart.REQUEST, full.requestBody), content(full.id, BodyPart.RESPONSE, full.responseBody)))
                            to.write(bytes)
                            pieces += Piece(full.timeMs, written, bytes.size.toLong())
                            written += bytes.size
                            done()
                        }
                        is WsConnectionEntry -> sockets.getOrPut(e.id) { File(work, "socket-${sockets.size}") }
                        is WsMessageEntry -> sockets.getOrPut(e.connectionId) { File(work, "socket-${sockets.size}") }
                        else -> Unit
                    }
                }
            }
            // Every message of those connections, whatever the query asked for: a connection goes into the file whole.
            if (sockets.isNotEmpty()) {
                val every = NetworkQuery(
                    filter = io.yamsergey.dta.protocol.network.NetworkFilter(kinds = listOf(io.yamsergey.dta.protocol.network.EntryKind.WS_MESSAGE), runs = query.resolved().first?.runs),
                    redact = query.redact, archive = query.archive, archiveScope = query.archiveScope, ignoreSavedFilters = true,
                )
                walk(every) { e ->
                    val m = e as? WsMessageEntry ?: return@walk
                    val file = sockets[m.connectionId] ?: return@walk
                    val text = encode(Har.message(m, content(m.id, BodyPart.MESSAGE, m.payload)))
                    if (file.length() > 0) file.appendBytes(COMMA)
                    file.appendBytes(text)
                    carried.merge(m.connectionId, 1, Int::plus)
                    done()
                }
            }
            for ((id, file) in sockets) {
                val detail = try { entry(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
                val socket = detail?.entry as? WsConnectionEntry
                if (socket == null) { notExported += carried[id] ?: 0; continue }
                masks(detail.redaction)
                messages += carried[id] ?: 0
                val (head, tail) = Har.webSocketAround(socket)
                pieces += Piece(socket.timeMs, head = head, messages = file, tail = tail)
                done()
            }

            val document = DtaJson.encodeToString(JsonObject.serializer(), Har.document(emptyList(), version, Har.Redaction(redacted, masked.values.take(MAX_MASKED).toList(), (masked.size - MAX_MASKED).coerceAtLeast(0)), note = listOfNotNull(behind?.let(::unreadNote), scope?.takeIf { it.deviceNotRead }?.let { io.yamsergey.dta.present.Statements.deviceNotRead(it.notRead).detail }).joinToString(". ").ifEmpty { null }))
            val cut = document.indexOf("\"entries\":[]") + "\"entries\":[".length
            val written0 = files.write(output.path, "network.export", "har") { out ->
                out.write(document.substring(0, cut).toByteArray(Charsets.UTF_8))
                java.io.RandomAccessFile(spill, "r").use { from ->
                    val buffer = ByteArray(64 * 1024)
                    pieces.sortedBy { it.timeMs }.forEachIndexed { i, p ->
                        if (i > 0) out.write(COMMA)
                        if (p.head != null) {
                            out.write(p.head.toByteArray(Charsets.UTF_8))
                            p.messages?.takeIf { it.isFile }?.inputStream()?.use { it.copyTo(out) }
                            out.write(p.tail!!.toByteArray(Charsets.UTF_8))
                        } else {
                            from.seek(p.from)
                            var left = p.length
                            while (left > 0) {
                                val n = from.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                left -= n
                            }
                        }
                        done()
                    }
                }
                out.write(document.substring(cut).toByteArray(Charsets.UTF_8))
            }
            return NetworkExportResult(written0.path, sizeBytes = written0.sizeBytes, sha256 = written0.sha256, entries = pieces.size, webSocketMessages = messages, bodies = bodies, bodiesOmitted = omitted, messagesNotExported = notExported, recordsNotRead = behind, saved = saved, scope = scope,
                redaction = if (redacted) io.yamsergey.dta.protocol.network.RedactionInfo(masked = masked.values.take(MAX_MASKED).toList()) else null)
        } finally {
            work.deleteRecursively()
        }
    }

    private fun unreadNote(records: Long) =
        "$records records the device holds were not read by this computer and are not in this file: the app stopped answering; export again once it runs"

    private fun encode(o: JsonObject): ByteArray = DtaJson.encodeToString(JsonObject.serializer(), o).toByteArray(Charsets.UTF_8)

    companion object {
        /** Masked locations listed in the file; the rest are counted. */
        const val MAX_MASKED = 10_000
        private val COMMA = byteArrayOf(','.code.toByte())
    }

    private fun wire(c: Completeness) = c.name.lowercase().replace('_', '-')
}
