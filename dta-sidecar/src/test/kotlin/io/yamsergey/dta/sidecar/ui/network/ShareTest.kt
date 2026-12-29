package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsState
import io.yamsergey.dta.sidecar.settings.SidecarSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Share (feature 081, FR-013): cURL, request and response as text, and the HAR of the run; secrets as they are unless the person turned masking on. */
class ShareTest {
    @TempDir
    lateinit var dir: File

    private val utc = TimeZone.getTimeZone("UTC")
    private val token = "sk_live_abcdef0123456789abcdef"

    private fun post(n: Int = 1) = HttpEntry(
        id = "r1:$n", runId = "r1", timeMs = 1_766_580_123_000 + n, library = "okhttp3", method = "POST", url = "http://127.0.0.1:8090/login?q=osl",
        state = HttpState.COMPLETE, status = 200, durationMs = 20,
        requestHeaders = listOf(Header("authorization", "Bearer $token"), Header("content-type", "application/json")),
        responseHeaders = listOf(Header("content-type", "application/json"), Header("set-cookie", "session=$token; Path=/")),
        requestBody = BodyInfo(BodyPart.REQUEST, 40, contentType = "application/json", completeness = Completeness.COMPLETE),
        responseBody = BodyInfo(BodyPart.RESPONSE, 60, contentType = "application/json", completeness = Completeness.COMPLETE),
    )

    private val requestBody = """{"user":"ann","password":"hunter2hunter2"}"""
    private val responseBody = """{"access_token":"$token","ok":true}"""

    private fun api(vararg entries: io.yamsergey.dta.protocol.network.NetworkEntry) = FakeNetworkApi(entries.toList().asReversed()).also { a ->
        entries.filterIsInstance<HttpEntry>().forEach {
            a.bodies[it.id to BodyPart.REQUEST] = requestBody.toByteArray()
            a.bodies[it.id to BodyPart.RESPONSE] = responseBody.toByteArray()
        }
    }

    private fun settings(mask: Boolean = true) = SidecarSettings(File(dir, "settings.json")).also { it.maskSecretsInShare = mask }
    private fun share(api: FakeNetworkApi, mask: Boolean = true) = ShareModel(api, settings(mask), "1.0.2-test", File(dir, "cache"), utc)
    private fun view(api: FakeNetworkApi, id: String = "r1:1") = EntryModel.load(api, id, utc)

    @Test
    fun `curl has method url headers and body, and masks secrets without fingerprints when asked`() {
        val a = api(post())
        val out = share(a).curl(view(a), requestBody)
        assertTrue(out.text.startsWith("curl -X POST 'http://127.0.0.1:8090/login?q=osl'"), out.text)
        assertTrue(out.text.contains("-H 'content-type: application/json'"), out.text)
        assertFalse(out.text.contains(token), "the token is masked")
        assertFalse(out.text.contains("hunter2hunter2"), "the password in the body is masked")
        assertTrue(out.text.contains("Bearer [redacted len=${token.length}]"), out.text)
        assertFalse(" #" in out.text, "no fingerprint: the phone has no key the computer's would match")
        assertTrue(out.masked > 0)
    }

    @Test
    fun `the sheet's cURL line shows what will be shared, masked or not`() {
        val a = api(post().copy(url = "http://127.0.0.1:8099/echo?access_token=SEED-QUERY-123&page="))
        val masked = share(a).curlPreview(view(a))
        assertEquals(share(a).curl(view(a), requestBody).text.lineSequence().first().removeSuffix(" \\"), masked)
        assertFalse("SEED-QUERY-123" in masked, masked)
        assertTrue("[redacted len=14]" in masked, masked)
        assertTrue("SEED-QUERY-123" in share(a, mask = false).curlPreview(view(a)))
        val sheet = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/ShareSheet.kt").readText()
        assertTrue("curlPreview(" in sheet && "url.take(" !in sheet)
    }

    @Test
    fun `curl is as it was sent when masking is turned off`() {
        val a = api(post())
        val out = share(a, mask = false).curl(view(a), requestBody)
        assertTrue(out.text.contains("authorization: Bearer $token"), out.text)
        assertTrue(out.text.contains("hunter2hunter2"), out.text)
        assertEquals(0, out.masked)
    }

    @Test
    fun `text has the request and the response with headers and bodies`() {
        val a = api(post())
        val out = share(a, mask = false).text(view(a), requestBody, responseBody)
        val lines = out.text.lines()
        assertEquals("POST http://127.0.0.1:8090/login?q=osl", lines[0])
        assertTrue(out.text.contains("content-type: application/json\n\n$requestBody"), out.text)
        assertTrue(out.text.contains("200\ncontent-type: application/json"), out.text)
        assertTrue(out.text.endsWith(responseBody), out.text)
    }

    @Test
    fun `text masks by default and says where a body is not text`() {
        val a = api(post())
        val out = share(a).text(view(a), requestBody, null)
        assertFalse(out.text.contains(token))
        assertTrue(out.text.contains("(response body is not text)"), out.text)
    }

    @Test
    fun `the HAR holds every request of the run with bodies and says how big it is`() {
        val a = api(post(1), post(2), post(3))
        val har = share(a, mask = false).har()
        assertEquals(3, har.entries)
        assertEquals(6, har.bodies)
        assertEquals(0, har.bodiesOmitted)
        assertTrue(har.file.isFile)
        assertEquals(har.file.length(), har.sizeBytes)
        assertEquals("3 requests · ${io.yamsergey.dta.present.Units.bytes(har.sizeBytes)}", har.summary)
        val log = Json.parseToJsonElement(har.file.readText()).jsonObject["log"]!!.jsonObject
        assertEquals("1.2", log["version"]!!.jsonPrimitive.content)
        val entries = log["entries"]!!.jsonArray
        assertEquals(3, entries.size)
        val first = entries[0].jsonObject
        assertEquals("POST", first["request"]!!.jsonObject["method"]!!.jsonPrimitive.content)
        assertEquals(responseBody, first["response"]!!.jsonObject["content"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("1.0.2-test", log["creator"]!!.jsonObject["version"]!!.jsonPrimitive.content)
    }

    /** D-409: a run's HAR is written as it is read, so its size does not have to fit in the process's memory. */
    @Test
    fun `the HAR's entries are on disk before the last one is read`() {
        val a = api(post(1), post(2), post(3))
        val onDisk = ArrayList<Long>()
        val watched = object : io.yamsergey.dta.sidecar.link.NetworkApi by a {
            override fun entry(id: String, around: String?, limit: Int?): NetworkEntryDetail {
                onDisk += File(dir, "cache").listFiles().orEmpty().sumOf { it.length() }
                return a.entry(id, around, limit)
            }
        }
        val har = ShareModel(watched, settings(false), "1.0.2-test", File(dir, "cache"), utc).har()
        assertTrue(onDisk.size == 3 && onDisk[0] == 0L && onDisk[1] > 0 && onDisk[2] > onDisk[1], "on disk before each entry: $onDisk")
        assertEquals(listOf(har.file), File(dir, "cache").listFiles()!!.toList(), "nothing else is left")
        assertEquals(3, Json.parseToJsonElement(har.file.readText()).jsonObject["log"]!!.jsonObject["entries"]!!.jsonArray.size)
    }

    @Test
    fun `the HAR masks secrets by default and says it did`() {
        val a = api(post())
        val har = share(a).har()
        val text = har.file.readText()
        assertFalse(text.contains(token), "no token in the file")
        assertFalse(text.contains("hunter2hunter2"))
        assertTrue(har.redacted)
        assertTrue(har.masked > 0)
        assertTrue("[redacted len=N];" in text && "fingerprint" !in text, "the file says how it is masked")
        val log = Json.parseToJsonElement(text).jsonObject["log"]!!.jsonObject
        assertEquals("true", log["_dta"]!!.jsonObject["redaction"]!!.jsonObject["applied"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the HAR is unmasked when masking is off and says so`() {
        val a = api(post())
        val har = share(a, mask = false).har()
        assertTrue(har.file.readText().contains(token))
        assertFalse(har.redacted)
        val log = Json.parseToJsonElement(har.file.readText()).jsonObject["log"]!!.jsonObject
        assertEquals("false", log["_dta"]!!.jsonObject["redaction"]!!.jsonObject["applied"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a body that is gone is counted and noted in the file`() {
        val a = api(post())
        a.bodies.remove("r1:1" to BodyPart.RESPONSE)
        val har = share(a, mask = false).har()
        assertEquals(1, har.bodies)
        assertEquals(1, har.bodiesOmitted)
        val content = Json.parseToJsonElement(har.file.readText()).jsonObject["log"]!!.jsonObject["entries"]!!.jsonArray[0].jsonObject["response"]!!.jsonObject["content"]!!.jsonObject
        assertTrue(content["comment"]!!.jsonPrimitive.content.contains("not exported"), content.toString())
    }

    @Test
    fun `a socket goes in as a websocket entry with its messages`() {
        val ws = WsConnectionEntry("r1:9", "r1", 1_766_580_000_000, "okhttp3-ws", url = "wss://example.org/live", state = WsState.OPEN, messageCount = 2)
        fun msg(n: Int, d: Direction, t: String) = WsMessageEntry("r1:1$n", "r1", 1_766_580_001_000L + n, "okhttp3-ws", connectionId = "r1:9", direction = d, opcode = MessageOpcode.TEXT,
            payload = BodyInfo(BodyPart.MESSAGE, t.length.toLong(), completeness = Completeness.COMPLETE, preview = t))
        val a = api(ws, msg(1, Direction.OUT, "hello"), msg(2, Direction.IN, "world"))
        a.details["r1:9"] = NetworkEntryDetail(ws, messages = listOf(msg(1, Direction.OUT, "hello"), msg(2, Direction.IN, "world")))
        a.bodies["r1:11" to BodyPart.MESSAGE] = "hello".toByteArray()
        a.bodies["r1:12" to BodyPart.MESSAGE] = "world".toByteArray()
        val har = share(a, mask = false).har()
        assertEquals(1, har.entries)
        assertEquals(2, har.messages)
        val entry = Json.parseToJsonElement(har.file.readText()).jsonObject["log"]!!.jsonObject["entries"]!!.jsonArray[0].jsonObject
        assertEquals(2, entry["_webSocketMessages"]!!.jsonArray.size)
    }

    /**
     * D-419: a connection's entry lists its first 1000 messages only, and the file held just those, saying nothing. Every
     * message goes in, and one its row already holds whole is not asked for again (each such read walked the app's journal).
     */
    @Test
    fun `a socket goes into the HAR with every message, none of them asked for one by one`() {
        val ws = WsConnectionEntry("r1:9", "r1", 1_766_580_000_000, "okhttp3-ws", url = "wss://example.org/live", state = WsState.OPEN, messageCount = 2_500)
        val messages = (1..2_500).map { n ->
            val t = "m$n"
            WsMessageEntry("r1:${100 + n}", "r1", 1_766_580_001_000L + n, "okhttp3-ws", connectionId = "r1:9", direction = Direction.IN, opcode = MessageOpcode.TEXT,
                payload = BodyInfo(BodyPart.MESSAGE, t.length.toLong(), completeness = Completeness.COMPLETE, preview = t))
        }
        val a = api(ws, *messages.toTypedArray())
        a.details["r1:9"] = NetworkEntryDetail(ws, messages = messages.take(1_000), messagesTruncated = 1_500)
        val har = share(a, mask = false).har()
        val sent = Json.parseToJsonElement(har.file.readText()).jsonObject["log"]!!.jsonObject["entries"]!!.jsonArray.single().jsonObject["_webSocketMessages"]!!.jsonArray
        assertEquals((1..2_500).map { "m$it" }, sent.map { it.jsonObject["data"]!!.jsonPrimitive.content })
        assertEquals(2_500, har.messages)
        assertTrue(a.ranges.isEmpty(), "${a.ranges.size} reads of the app for messages the list held")
        assertEquals(listOf(har.file), File(dir, "cache").listFiles()!!.toList())
    }

    /** D-419: what could not be read is said, in the sheet and in the file. */
    @Test
    fun `an entry that cannot be read is said to be left out`() {
        val a = api(post(1), post(2))
        val failing = object : io.yamsergey.dta.sidecar.link.NetworkApi by a {
            override fun entry(id: String, around: String?, limit: Int?): NetworkEntryDetail = if (id == "r1:2") throw IllegalStateException("gone") else a.entry(id, around, limit)
        }
        val har = ShareModel(failing, settings(false), "1.0.2-test", File(dir, "cache"), utc).har()
        assertTrue("1 request could not be read and is not in it" in har.summary, har.summary)
        assertTrue("1 request could not be read and is not in it" in har.file.readText())
    }

    @Test
    fun `the HAR is of the app's current run, as the list is`() {
        val a = api(post())
        share(a).har()
        assertTrue(a.queries.isNotEmpty())
        assertTrue(a.queries.all { it.filter?.runs == io.yamsergey.dta.protocol.network.RunScope.CURRENT }, a.queries.toString())
    }

    @Test
    fun `an empty run shares nothing and says so`() {
        val har = share(FakeNetworkApi(emptyList())).har()
        assertEquals(0, har.entries)
        assertEquals("0 requests · ${io.yamsergey.dta.present.Units.bytes(har.sizeBytes)}", har.summary)
    }

    @Test
    fun `the HAR row's count and size are one reading of what the export writes`() {
        val a = api(post(1), post(2))
        val one = post(1).let { (it.requestBody?.storedBytes ?: 0) + (it.responseBody?.storedBytes ?: 0) }
        val size = share(a).harSize()
        assertEquals(1, a.queries.size, "one listing gives both figures")
        assertEquals(2, size.requests)
        assertEquals(2 * one, size.bodies)
        assertEquals(io.yamsergey.dta.protocol.network.EntryKind.entries.filter { it.name.startsWith("WS") || it.name == "HTTP" }.toSet(), a.queries.last().filter!!.kinds!!.toSet())
        assertEquals(share(a).har().entries, size.requests)
        assertEquals("2 requests · bodies ${io.yamsergey.dta.present.Units.bytes(2 * one)} · opens in browser DevTools", ShareModel.harLine(size))
        assertEquals("opens in browser DevTools", ShareModel.harLine(null))
        // The run grows: the next reading moves both.
        val grown = share(api(post(1), post(2), post(3))).harSize()
        assertEquals(3, grown.requests)
        assertEquals(3 * one, grown.bodies)
    }

    @Test
    fun `the cURL row says what its one line leaves out`() {
        val a = api(post())
        assertEquals("+2 more lines · body 40 B", share(a).curlLeftOut(view(a)))
        val get = api(post().copy(method = "GET", requestHeaders = listOf(Header("accept", "*/*")), requestBody = null))
        assertEquals("+1 more line", share(get).curlLeftOut(view(get)))
        val bare = api(post().copy(method = "GET", requestHeaders = emptyList(), requestBody = null))
        assertNull(share(bare).curlLeftOut(view(bare)))
    }

}
