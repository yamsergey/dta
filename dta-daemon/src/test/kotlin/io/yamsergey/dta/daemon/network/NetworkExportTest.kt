package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.Coverage
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.NetworkExportResult
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.Order
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Feature 026: the export pages through the list, takes full entries and bodies, and groups messages. */
class NetworkExportTest {
    private val get = HttpEntry("r1:1", "r1", 1_000, "okhttp3", method = "GET", url = "http://h/a", state = HttpState.COMPLETE, status = 200,
        responseBody = BodyInfo(BodyPart.RESPONSE, 2, contentType = "application/json", completeness = Completeness.COMPLETE))
    private val zip = HttpEntry("r1:2", "r1", 2_000, "okhttp3", method = "GET", url = "http://h/z", state = HttpState.COMPLETE, status = 200,
        responseBody = BodyInfo(BodyPart.RESPONSE, 3, contentType = "application/zip", binary = true, completeness = Completeness.COMPLETE))
    private val unread = HttpEntry("r1:3", "r1", 3_000, "urlconnection", method = "POST", url = "http://h/u", state = HttpState.COMPLETE, status = 200,
        responseBody = BodyInfo(BodyPart.RESPONSE, 0, declaredBytes = 41, completeness = Completeness.NOT_READ, completenessReason = "the app closed the body without reading it"))
    private val socket = WsConnectionEntry("r1:4", "r1", 4_000, "okhttp3-ws", url = "ws://h/ws", state = WsState.OPEN, openedAtMs = 4_010)
    private val m1 = WsMessageEntry("r1:5", "r1", 5_000, "okhttp3-ws", connectionId = "r1:4", direction = Direction.OUT, opcode = MessageOpcode.TEXT,
        payload = BodyInfo(BodyPart.MESSAGE, 2, completeness = Completeness.COMPLETE))
    private val m2 = m1.copy(id = "r1:6", timeMs = 6_000, direction = Direction.IN)

    private val listed: List<NetworkEntry> = listOf(get, zip, unread, m1, m2) // the socket itself is filtered out
    private val queries = mutableListOf<NetworkQuery>()
    private val bytes = mapOf(("r1:1" to BodyPart.RESPONSE) to "{}".toByteArray(), ("r1:2" to BodyPart.RESPONSE) to byteArrayOf(1, 2, 3),
        ("r1:5" to BodyPart.MESSAGE) to "hi".toByteArray(), ("r1:6" to BodyPart.MESSAGE) to "yo".toByteArray())

    private val export = NetworkExport(
        page = { q ->
            queries += q
            // Two pages of at most 2 entries, oldest first.
            val start = q.before?.toInt() ?: 0
            val slice = listed.drop(start).take(2)
            NetworkPage(slice, next = (start + 2).takeIf { it < listed.size }?.toString(), coverage = Coverage(searched = 5, stored = 5, persisted = true))
        },
        entry = { id ->
            when (id) {
                "r1:4" -> NetworkEntryDetail(socket, messages = listOf(m1), messagesTruncated = 1) // as a connection lists only its first ones
                "r1:1" -> NetworkEntryDetail(get.copy(responseHeaders = listOf(Header("Content-Type", "application/json"))))
                else -> NetworkEntryDetail(listed.first { it.id == id })
            }
        },
        body = { id, part, file -> file.writeBytes(bytes[id to part] ?: error("no body")); null },
        version = "0.10.0",
        pageSize = 2,
    )

    @Test
    fun `every listed entry once, with headers, bodies and its socket's messages`() = runBlocking {
        val out = File(Files.createTempDirectory("har").toFile(), "s.har")
        val result = export.export(NetworkQuery(), out)
        // 077 A1: the export is written by the one file writer, so it states size and sha256 like every other file target.
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(out.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals(NetworkExportResult(out.path, entries = 4, webSocketMessages = 2, bodies = 4, bodiesOmitted = 1, messagesNotExported = 0, sizeBytes = out.length(), sha256 = sha), result)
        assertEquals(listOf(Order.OLDEST_FIRST), queries.map { it.order }.distinct())
        assertEquals(listOf(null, "2", "4"), queries.map { it.before }.take(3))

        val entries = Json.parseToJsonElement(out.readText()).jsonObject["log"]!!.jsonObject["entries"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("http://h/a", "http://h/z", "http://h/u", "ws://h/ws"), entries.map { it["request"]!!.jsonObject["url"]!!.jsonPrimitive.content })
        val first = entries[0]["response"]!!.jsonObject
        assertEquals("Content-Type", first["headers"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("{}", first["content"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("AQID", entries[1]["response"]!!.jsonObject["content"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertTrue("not-read" in entries[2]["response"]!!.jsonObject["content"]!!.jsonObject["comment"]!!.jsonPrimitive.content)
        // A body left out keeps the size it has; only its text is missing, and the comment says why.
        val left = entries[2]["response"]!!.jsonObject
        assertEquals(listOf("41", "41"), listOf(left["content"]!!.jsonObject["size"], left["bodySize"]).map { it!!.jsonPrimitive.content })
        assertEquals(null, left["content"]!!.jsonObject["text"])
        assertEquals(listOf("hi", "yo"), entries[3]["_webSocketMessages"]!!.jsonArray.map { it.jsonObject["data"]!!.jsonPrimitive.content })
    }

    /** D-418: the client waits as long as the export gets on; each entry and message written is said. */
    @Test
    fun `the export says each piece it has done`() = runBlocking {
        var pieces = 0
        kotlinx.coroutines.withContext(io.yamsergey.dta.daemon.server.RequestProgress { pieces++ }) {
            export.export(NetworkQuery(), File(Files.createTempDirectory("har").toFile(), "s.har"))
        }
        assertTrue(pieces >= 6, "3 requests, 2 messages and a socket; said $pieces")
    }

    /**
     * D-418: each message of a masked export (an agent's) was read as a body, one request to the app each, and a long run
     * took hours. A row whose preview is the whole message, with nothing masked in it, is the message.
     */
    @Test
    fun `a redacted export reads only the messages whose rows do not hold them as they may be written`() = runBlocking {
        fun message(id: String, preview: String, stored: Int) = m1.copy(id = id, payload = BodyInfo(BodyPart.MESSAGE, stored.toLong(), completeness = Completeness.COMPLETE, preview = preview))
        val whole = message("r1:5", "hi", 2)
        val masked = message("r1:6", "[redacted len=9]", 16)
        val read = mutableListOf<String>()
        val redacting = NetworkExport(
            page = { NetworkPage(listOf(whole, masked), coverage = Coverage(searched = 2, stored = 2, persisted = true)) },
            entry = { NetworkEntryDetail(socket) },
            body = { id, _, file -> read += id; file.writeBytes("read".toByteArray()); null },
            version = "0.10.0",
            redacted = true,
        )
        val out = File(Files.createTempDirectory("har").toFile(), "s.har")
        redacting.export(NetworkQuery(redact = true), out)
        assertEquals(listOf("r1:6"), read)
        assertTrue("\"data\":\"hi\"" in out.readText())
    }

    /** NET-EXP-014 (071 FR-004): the export states the scope its list answered, what lies outside included. */
    @Test
    fun `a file made from the copy of a stopped app says so inside it`() = runBlocking {
        val scope = io.yamsergey.dta.protocol.network.HistoryScope(false, 1, deviceNotRead = true, notRead = "the app is not running: this is the copy")
        val copied = NetworkExport(
            page = { NetworkPage(listOf(get), coverage = Coverage(searched = 1, stored = 1, persisted = true), scope = scope) },
            entry = { NetworkEntryDetail(get) },
            body = { _, _, file -> file.writeBytes("{}".toByteArray()); null },
            version = "0.10.0",
        )
        val out = File(Files.createTempDirectory("har").toFile(), "s.har")
        copied.export(NetworkQuery(), out)
        assertTrue("the app is not running: this is the copy" in out.readText())
    }

    /** A file with no entry from a stopped app this computer has no copy of would read as "the app made no request". */
    @Test
    fun `an empty file of a stopped app says inside it that the recorded history was not read`() = runBlocking {
        val scope = io.yamsergey.dta.protocol.network.HistoryScope(false, 0, deviceNotRead = true)
        val empty = NetworkExport(
            page = { NetworkPage(emptyList(), coverage = Coverage(searched = 0, stored = 0, persisted = true), scope = scope) },
            entry = { error("no entry") },
            body = { _, _, _ -> error("no body") },
            version = "0.10.0",
        )
        val out = File(Files.createTempDirectory("har").toFile(), "s.har")
        empty.export(NetworkQuery(), out)
        assertTrue("was not read" in out.readText(), out.readText())
    }

    @Test
    fun `the result states the scope the list answered`() = runBlocking {
        val scope = io.yamsergey.dta.protocol.network.HistoryScope(false, 7, io.yamsergey.dta.protocol.network.ScopeRun("r1", 7, 1_000), outside = 5)
        val scoped = NetworkExport(
            page = { q -> NetworkPage(listOf(get), coverage = Coverage(searched = 1, stored = 1, persisted = true), scope = scope.takeIf { q.before == null }) },
            entry = { NetworkEntryDetail(get) },
            body = { _, _, file -> file.writeBytes("{}".toByteArray()); null },
            version = "0.10.0",
        )
        val result = scoped.export(NetworkQuery(), File(Files.createTempDirectory("har").toFile(), "s.har"))
        assertEquals(scope, result.scope)
    }

    /** 072 B2 (FR-013): the file says whether it is redacted, and lists what was masked with the fingerprints agents read. */
    @Test
    fun `the file states redacted or unredacted, with the masked locations and their fingerprints`() = runBlocking {
        val masked = io.yamsergey.dta.protocol.network.MaskedLocation("entry r1:1 request.header Authorization", "3f9a2c81d04e", 212)
        val bodyMasked = io.yamsergey.dta.protocol.network.MaskedLocation("entry r1:1 response body \$.token", "3f9a2c81d04e", 212)
        fun exported(redacted: Boolean): kotlinx.serialization.json.JsonObject {
            val out = File(Files.createTempDirectory("har").toFile(), "s.har")
            val e = NetworkExport(
                page = { NetworkPage(listOf(get), coverage = Coverage(searched = 1, stored = 1, persisted = true)) },
                entry = { NetworkEntryDetail(get, redaction = if (redacted) io.yamsergey.dta.protocol.network.RedactionInfo(masked = listOf(masked)) else null) },
                body = { _, _, file -> file.writeBytes("{}".toByteArray()); if (redacted) io.yamsergey.dta.protocol.network.RedactionInfo(masked = listOf(bodyMasked, masked)) else null },
                version = "0.10.0",
                redacted = redacted,
            )
            runBlocking { e.export(NetworkQuery(), out) }
            return Json.parseToJsonElement(out.readText()).jsonObject["log"]!!.jsonObject
        }
        val redacted = exported(true)
        assertTrue("redacted" in redacted["creator"]!!.jsonObject["comment"]!!.jsonPrimitive.content, redacted["creator"].toString())
        val says = redacted["_dta"]!!.jsonObject["redaction"]!!.jsonObject
        assertEquals("true", says["applied"]!!.jsonPrimitive.content)
        val list = says["masked"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("entry r1:1 request.header Authorization", "entry r1:1 response body \$.token"), list.map { it["place"]!!.jsonPrimitive.content }, "each place once")
        assertEquals(setOf("3f9a2c81d04e"), list.map { it["fingerprint"]!!.jsonPrimitive.content }.toSet())
        assertEquals("212", list[0]["length"]!!.jsonPrimitive.content)
        val plain = exported(false)
        assertTrue("unredacted" in plain["creator"]!!.jsonObject["comment"]!!.jsonPrimitive.content, plain["creator"].toString())
        assertEquals("false", plain["_dta"]!!.jsonObject["redaction"]!!.jsonObject["applied"]!!.jsonPrimitive.content)
    }

    /** D-109: the answer says what the file holds (the CLI/MCP text states it from here); the plugin's unredacted export says nothing was masked. */
    @Test
    fun `the result carries what was masked in the file`() = runBlocking {
        val masked = io.yamsergey.dta.protocol.network.MaskedLocation("entry r1:1 request.header Authorization", "3f9a2c81d04e", 212)
        fun result(redacted: Boolean): NetworkExportResult {
            val out = File(Files.createTempDirectory("har").toFile(), "s.har")
            return runBlocking {
                NetworkExport(
                    page = { NetworkPage(listOf(get), coverage = Coverage(searched = 1, stored = 1, persisted = true)) },
                    entry = { NetworkEntryDetail(get, redaction = if (redacted) io.yamsergey.dta.protocol.network.RedactionInfo(masked = listOf(masked)) else null) },
                    body = { _, _, file -> file.writeBytes("{}".toByteArray()); null },
                    version = "0.10.0",
                    redacted = redacted,
                ).export(NetworkQuery(), out)
            }
        }
        val on = result(true).redaction!!
        assertEquals(true, on.applied)
        assertEquals(listOf(masked), on.masked)
        assertEquals(false, result(false).redaction?.applied ?: false)
    }

    /** D-110: an entry's list-form previews are masked in the entry detail but are not in the file; the file lists only the masks it holds. */
    @Test
    fun `masks of an entry's previews are not listed for the file`() = runBlocking {
        val header = io.yamsergey.dta.protocol.network.MaskedLocation("entry r1:1 request.header Authorization", "3f9a2c81d04e", 212)
        val preview = io.yamsergey.dta.protocol.network.MaskedLocation("entry r1:1 response preview text access_token", "64414fd18199", 239)
        val out = File(Files.createTempDirectory("har").toFile(), "s.har")
        val result = NetworkExport(
            page = { NetworkPage(listOf(get), coverage = Coverage(searched = 1, stored = 1, persisted = true)) },
            entry = { NetworkEntryDetail(get, redaction = io.yamsergey.dta.protocol.network.RedactionInfo(masked = listOf(header, preview))) },
            body = { _, _, file -> file.writeBytes("{}".toByteArray()); null },
            version = "0.10.0",
            redacted = true,
        ).export(NetworkQuery(), out)
        val inFile = Json.parseToJsonElement(out.readText()).jsonObject["log"]!!.jsonObject["_dta"]!!.jsonObject["redaction"]!!.jsonObject["masked"]!!.jsonArray
        assertEquals(listOf("3f9a2c81d04e"), inFile.map { it.jsonObject["fingerprint"]!!.jsonPrimitive.content })
        assertEquals(listOf(header), result.redaction!!.masked)
    }

    /** D-179: the export's scratch is under the DTA home, and nothing of it is left, whether the bodies were read or not. */
    @Test
    fun `the scratch is under the DTA home and removed after the export, also when a body fails after it was written`() {
        val home = Files.createTempDirectory("har-home").toFile()
        val scratch = io.yamsergey.dta.client.DtaHome(home).scratch
        val seen = mutableListOf<File>()
        fun run(fail: Boolean) {
            val out = File(home, "s.har")
            runBlocking {
                NetworkExport(
                    page = { NetworkPage(listOf(get), coverage = Coverage(searched = 1, stored = 1, persisted = true)) },
                    entry = { NetworkEntryDetail(get) },
                    body = { _, _, file -> seen += file; file.writeBytes("{}".toByteArray()); if (fail) error("the daemon lost the body") else null },
                    version = "0.10.0",
                    scratch = scratch,
                ).export(NetworkQuery(), out)
            }
        }
        run(fail = false)
        run(fail = true)
        val under = File(home, "tmp/export").canonicalPath + File.separator
        assertTrue(seen.isNotEmpty() && seen.all { it.canonicalPath.startsWith(under) }, seen.toString())
        assertEquals(emptyList(), File(home, "tmp/export").listFiles().orEmpty().toList(), "nothing is left in the scratch")
    }
}
