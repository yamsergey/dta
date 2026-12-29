package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsState
import java.io.ByteArrayOutputStream
import java.util.TimeZone
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An entry on the phone (feature 081, US1): Overview, Request, Response from `network_entry`; bodies by range pages with the left-out stated. */
class EntryModelTest {
    private val utc = TimeZone.getTimeZone("UTC")

    private fun body(part: BodyPart, bytes: Int, type: String?, encoding: String? = null, binary: Boolean = false, completeness: Completeness = Completeness.COMPLETE, reason: String? = null) =
        BodyInfo(part, bytes.toLong(), contentType = type, encoding = encoding, binary = binary, completeness = completeness, completenessReason = reason)

    private fun entryWith(responseBody: BodyInfo?, requestBody: BodyInfo? = null, interventions: List<InterventionRecord> = emptyList()) = HttpEntry(
        id = "r1:1", runId = "r1", timeMs = 1_766_580_123_000, library = "okhttp3", method = "GET", url = "http://127.0.0.1:8090/weather/places?q=osl",
        state = HttpState.COMPLETE, status = 200, durationMs = 22, protocol = "h2",
        requestHeaders = listOf(Header("accept", "application/json"), Header("user-agent", "okhttp/4")),
        responseHeaders = listOf(Header("content-type", "application/json"), Header("content-length", "104")),
        requestBody = requestBody, responseBody = responseBody, interventions = interventions,
    )

    private fun api(entry: HttpEntry, vararg bodies: Pair<BodyPart, ByteArray>) = FakeNetworkApi(listOf(entry)).also { a -> bodies.forEach { (p, b) -> a.bodies[entry.id to p] = b } }

    @Test
    fun `overview states what the request was`() {
        val view = EntryModel.load(api(entryWith(body(BodyPart.RESPONSE, 104, "application/json"))), "r1:1", utc)
        val rows = view.overview.associate { it.name to it.value }
        assertEquals("http://127.0.0.1:8090/weather/places?q=osl", rows["URL"])
        assertEquals("GET", rows["Method"])
        assertEquals("200", rows["Status"])
        assertEquals("22 ms", rows["Duration"])
        assertEquals("h2", rows["Protocol"])
        assertEquals("okhttp", rows["Library"])
        assertTrue(rows["Started"]!!.contains("2025-12-24"), rows["Started"])
        assertEquals("GET /weather/places?q=osl", view.title)
        assertTrue(view.subtitle.startsWith("200 · 22 ms"), view.subtitle)
    }

    @Test
    fun `request and response keep their headers in order`() {
        val view = EntryModel.load(api(entryWith(null)), "r1:1", utc)
        assertEquals(listOf("accept" to "application/json", "user-agent" to "okhttp/4"), view.request.headers.map { it.name to it.value })
        assertEquals(listOf("content-type", "content-length"), view.response!!.headers.map { it.name })
        assertNull(view.response!!.body)
    }

    @Test
    fun `what a rule or script did is listed by its name`() {
        val rule = InterventionRecord(scriptId = "a1", scriptName = "Delay 1.5 s · /weather/places", rule = true, delayMs = 1500, description = "delayed 1.5 s")
        val view = EntryModel.load(api(entryWith(null, interventions = listOf(rule))), "r1:1", utc)
        assertEquals(listOf("Delay 1.5 s · /weather/places: delayed 1.5 s"), view.interventions)
    }

    @Test
    fun `a small json body is read whole as text`() {
        val json = """{"a":1,"b":[1,2]}"""
        val a = api(entryWith(body(BodyPart.RESPONSE, json.length, "application/json")), BodyPart.RESPONSE to json.toByteArray())
        val view = EntryModel.load(a, "r1:1", utc)
        val model = BodyModel(a, "r1:1", BodyPart.RESPONSE, view.response!!.body!!)
        val content = assertIs<BodyContent.Text>(model.read())
        assertEquals(json, content.text)
        assertTrue(content.json)
        assertEquals(0, content.leftOut)
        assertNull(content.statement)
    }

    @Test
    fun `a body larger than a page states what is left out and reads on request`() {
        val text = "x".repeat(25)
        val a = api(entryWith(body(BodyPart.RESPONSE, 25, "text/plain")), BodyPart.RESPONSE to text.toByteArray())
        val info = body(BodyPart.RESPONSE, 25, "text/plain")
        val model = BodyModel(a, "r1:1", BodyPart.RESPONSE, info, pageBytes = 10)
        val first = assertIs<BodyContent.Text>(model.read())
        assertEquals(10, first.text.length)
        assertEquals(15, first.leftOut)
        assertTrue(first.statement!!.contains("15 B left out"), first.statement)
        val second = assertIs<BodyContent.Text>(model.readMore())
        assertEquals(20, second.text.length)
        assertEquals(5, second.leftOut)
        val third = assertIs<BodyContent.Text>(model.readMore())
        assertEquals(text, third.text)
        assertEquals(0, third.leftOut)
        assertNull(third.statement)
        assertEquals(listOf(0L, 10L, 20L), a.ranges.map { it.second })
    }

    @Test
    fun `a text cut inside a character is not shown broken`() {
        val text = "ä".repeat(10) // 20 bytes
        val a = api(entryWith(body(BodyPart.RESPONSE, 20, "text/plain")), BodyPart.RESPONSE to text.toByteArray())
        val model = BodyModel(a, "r1:1", BodyPart.RESPONSE, body(BodyPart.RESPONSE, 20, "text/plain"), pageBytes = 5)
        val first = assertIs<BodyContent.Text>(model.read())
        assertEquals("ää", first.text)
        assertEquals(16, first.leftOut)
        val all = generateSequence(first as BodyContent) { model.readMore().takeIf { c -> c.leftOut > 0 } }.last()
        assertEquals(text, (model.readMore() as BodyContent.Text).text)
        assertEquals(0, all.leftOut.coerceAtMost(0))
    }

    @Test
    fun `a gzip body is decoded`() {
        val raw = """{"hello":"world"}""".toByteArray()
        val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(raw) } }.toByteArray()
        val info = body(BodyPart.RESPONSE, gz.size, "application/json", encoding = "gzip")
        val a = api(entryWith(info), BodyPart.RESPONSE to gz)
        val content = assertIs<BodyContent.Text>(BodyModel(a, "r1:1", BodyPart.RESPONSE, info).read())
        assertEquals("""{"hello":"world"}""", content.text)
        assertEquals(0, content.leftOut)
    }

    @Test
    fun `an encoding that cannot be undone is stated and the bytes are shown as binary`() {
        val info = body(BodyPart.RESPONSE, 6, "application/json", encoding = "br")
        val a = api(entryWith(info), BodyPart.RESPONSE to byteArrayOf(1, 2, 3, 4, 5, 6))
        val content = assertIs<BodyContent.Binary>(BodyModel(a, "r1:1", BodyPart.RESPONSE, info).read())
        assertTrue(content.note!!.contains("br"), content.note)
    }

    @Test
    fun `an image is handed on as bytes with its type`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
        val info = body(BodyPart.RESPONSE, png.size, "image/png", binary = true)
        val a = api(entryWith(info), BodyPart.RESPONSE to png)
        val content = assertIs<BodyContent.Image>(BodyModel(a, "r1:1", BodyPart.RESPONSE, info).read())
        assertEquals("image/png", content.mime)
        assertTrue(content.bytes.contentEquals(png))
    }

    @Test
    fun `protobuf is shown by field numbers with the stated note`() {
        val bytes = byteArrayOf(0x08, 0x96.toByte(), 0x01, 0x12, 0x03, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte())
        val info = body(BodyPart.RESPONSE, bytes.size, "application/x-protobuf", binary = true)
        val a = api(entryWith(info), BodyPart.RESPONSE to bytes)
        val content = assertIs<BodyContent.Protobuf>(BodyModel(a, "r1:1", BodyPart.RESPONSE, info).read())
        assertEquals("Fields by number. Field names need schemas: use DTA on your computer.", content.note)
        assertTrue(content.json.contains("\"1\""), content.json)
        assertTrue(content.json.contains("150"), content.json)
        assertTrue(content.json.contains("abc"), content.json)
    }

    @Test
    fun `xml is text with its note`() {
        val xml = "<a><b>1</b></a>"
        val info = body(BodyPart.RESPONSE, xml.length, "application/xml")
        val a = api(entryWith(info), BodyPart.RESPONSE to xml.toByteArray())
        val content = assertIs<BodyContent.Text>(BodyModel(a, "r1:1", BodyPart.RESPONSE, info).read())
        assertEquals(xml, content.text)
        assertEquals("XML tree on your computer", content.note)
        assertEquals(false, content.json)
    }

    @Test
    fun `other binary is a hex head with its size`() {
        val bytes = ByteArray(300) { it.toByte() }
        val info = body(BodyPart.RESPONSE, 300, "application/octet-stream", binary = true)
        val a = api(entryWith(info), BodyPart.RESPONSE to bytes)
        val content = assertIs<BodyContent.Binary>(BodyModel(a, "r1:1", BodyPart.RESPONSE, info).read())
        assertTrue(content.hex.startsWith("0000  00 01 02 03"), content.hex)
        assertEquals(300, content.total)
        assertTrue(content.note!!.contains("300 B"), content.note)
    }

    @Test
    fun `a body the app did not keep says why`() {
        val info = body(BodyPart.RESPONSE, 0, "application/json", completeness = Completeness.DROPPED, reason = "evicted")
        val a = api(entryWith(info))
        val missing = assertIs<BodyContent.Missing>(BodyModel(a, "r1:1", BodyPart.RESPONSE, info).read())
        assertTrue(missing.reason.contains("evicted"), missing.reason)
    }

    @Test
    fun `a body the device no longer has is stated not thrown`() {
        val info = body(BodyPart.RESPONSE, 50, "application/json")
        val a = api(entryWith(info))
        val missing = assertIs<BodyContent.Missing>(BodyModel(a, "r1:1", BodyPart.RESPONSE, info).read())
        assertTrue(missing.reason.startsWith("Couldn't read the body"), missing.reason)
    }

    @Test
    fun `an incomplete body says how much was kept`() {
        val info = body(BodyPart.RESPONSE, 4, "text/plain", completeness = Completeness.TRUNCATED, reason = "the per-body bound was hit")
        val a = api(entryWith(info), BodyPart.RESPONSE to "abcd".toByteArray())
        val content = assertIs<BodyContent.Text>(BodyModel(a, "r1:1", BodyPart.RESPONSE, info).read())
        assertTrue(content.note!!.contains("truncated"), content.note)
        assertTrue(content.note!!.contains("the per-body bound was hit"), content.note)
    }

    @Test
    fun `a socket connection lists its messages and handshake`() {
        val ws = WsConnectionEntry("r1:9", "r1", 1_766_580_000_000, "okhttp3-ws", url = "wss://example.org/live/prices", state = WsState.OPEN, openedAtMs = 1_766_580_000_100,
            handshakeHeaders = listOf(Header("upgrade", "websocket")), messageCount = 3)
        fun message(n: Int, d: Direction, text: String) = WsMessageEntry("r1:1$n", "r1", 1_766_580_001_000 + n, "okhttp3-ws", connectionId = "r1:9", direction = d, opcode = MessageOpcode.TEXT,
            payload = BodyInfo(BodyPart.MESSAGE, text.length.toLong(), completeness = Completeness.COMPLETE, preview = text))
        val a = FakeNetworkApi(listOf(ws))
        a.details["r1:9"] = NetworkEntryDetail(ws, messages = listOf(message(1, Direction.OUT, "subscribe"), message(2, Direction.IN, "{\"p\":1}")), messagesTruncated = 1)
        val view = EntryModel.load(a, "r1:9", utc)
        assertTrue(view.isSocket)
        assertEquals(listOf("subscribe", "{\"p\":1}"), view.messages.map { it.preview })
        assertEquals(listOf("↑", "↓"), view.messages.map { it.arrow })
        assertEquals(listOf("upgrade"), view.request.headers.map { it.name })
        assertEquals("Showing the first 2 of 3 messages.", view.messagesNote)
        assertEquals("open", view.overview.first { it.name == "State" }.value)
    }

    @Test
    fun `an entry that cannot be read throws what and why`() {
        val a = FakeNetworkApi(emptyList())
        a.failure = io.yamsergey.dta.protocol.rpc.RpcErrorException(-32602, "unknown entry id r1:7; it may have been evicted")
        val e = assertFailsWith<EntryUnreadable> { EntryModel.load(a, "r1:7", utc) }
        assertTrue(e.message!!.contains("evicted"), e.message)
    }

    // ---- A message row opens the message itself (the plugin's behaviour), with a link to its connection

    private val ws = WsConnectionEntry("r1:9", "r1", 1_766_580_000_000, "okhttp3-ws", url = "wss://example.org/live/prices", state = WsState.OPEN, messageCount = 3)
    private fun message(n: Int, text: String) = WsMessageEntry("r1:1$n", "r1", 1_766_580_001_000 + n, "okhttp3-ws", connectionId = "r1:9", url = "wss://example.org/live/prices", direction = Direction.IN, opcode = MessageOpcode.TEXT,
        payload = BodyInfo(BodyPart.MESSAGE, text.length.toLong(), completeness = Completeness.COMPLETE, preview = text))

    private fun socketApi(listed: List<WsMessageEntry>, others: List<WsMessageEntry> = emptyList()) = FakeNetworkApi(listOf<io.yamsergey.dta.protocol.network.NetworkEntry>(ws) + listed + others).also {
        it.details["r1:9"] = NetworkEntryDetail(ws, messages = listed)
    }

    @Test
    fun `the header and the note give one count and state the cut`() {
        val big = ws.copy(messageCount = 2537)
        val a = socketApi(listOf(message(1, "one")))
        a.details["r1:9"] = NetworkEntryDetail(big, messages = listOf(message(1, "one")), messagesBefore = 2536)
        val v = EntryModel.load(a, "r1:9", utc)
        assertEquals("open · 2537 messages", v.subtitle)
        assertEquals("Showing the last 1 of 2537 messages.", v.messagesNote)
        assertEquals(2536, v.messagesBefore)
        // The connection's counter says 2537, the app stores 39: say what the app kept, never a second total.
        a.details["r1:9"] = NetworkEntryDetail(big, messages = (1..39).map { message(it % 10, "m$it") })
        val kept = EntryModel.load(a, "r1:9", utc)
        assertEquals("open · 2537 messages", kept.subtitle)
        assertEquals("Showing all 39 the app kept, of 2537 messages.", kept.messagesNote)
        // Messages left out on both sides, none of them opened by anyone: both counts are named.
        a.details["r1:9"] = NetworkEntryDetail(big, messages = listOf(message(1, "one")), messagesBefore = 2476, messagesTruncated = 60)
        assertEquals("Showing 1 of 2537 messages: 2476 earlier, 60 later.", EntryModel.load(a, "r1:9", utc).messagesNote)
    }

    /** A live socket: the app's answer can hold more messages than its counter had when it was taken. */
    @Test
    fun `the Overview's Messages row gives the header's count`() {
        val behind = ws.copy(messageCount = 2381)
        val a = socketApi(listOf(message(1, "one")))
        a.details["r1:9"] = NetworkEntryDetail(behind, messages = (1..100).map { message(it % 10, "m$it") }, messagesBefore = 2291)
        val v = EntryModel.load(a, "r1:9", utc)
        assertEquals("open · 2391 messages", v.subtitle)
        assertEquals("2391", v.overview.first { it.name == "Messages" }.value)
    }

    @Test
    fun `more messages widens the window upwards and keeps the focus`() {
        val big = ws.copy(messageCount = 500)
        val a = socketApi(listOf(message(1, "one")))
        val first = message(5, "first loaded")
        a.details["r1:9"] = NetworkEntryDetail(big, messages = listOf(first, message(6, "x")), messagesBefore = 300)
        val v = EntryModel.load(a, "r1:9", utc)
        EntryModel.more(a, v)
        val call = a.entryCalls.last()
        assertEquals("r1:9", call.first)
        assertEquals(first.id, call.second, "around the first message it has")
        assertEquals(2 * (2 + EntryModel.MESSAGE_WINDOW), call.third)
    }

    @Test
    fun `a message id opens the message itself with its direction, time, size, format and a link to its connection`() {
        val m = message(2, """{"channel":"ticker","type":"update"}""")
        val a = socketApi(listOf(message(1, "one"), m))
        val v = EntryModel.load(a, "r1:12", utc)
        assertTrue(v.isMessage)
        assertFalse(v.isSocket)
        assertEquals("r1:12", v.entry.id, "the message, not its connection")
        assertEquals("Received", v.overview.first { it.name == "Direction" }.value)
        assertTrue(v.overview.first { it.name == "Time" }.value.matches(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}""")), v.overview.toString())
        assertEquals("36 B", v.overview.first { it.name == "Size" }.value)
        assertTrue(v.overview.any { it.name == "Format" }, v.overview.toString())
        assertEquals("ticker", v.overview.first { it.name == "Topic" }.value)
        assertEquals("r1:9", v.connectionId)
        assertEquals("WS /live/prices · open", v.connectionLabel)
        assertEquals("↓ Received", v.title)
        assertEquals(m.payload, v.messageBody)
        assertTrue(v.messages.isEmpty(), "no list of messages: one message")
        // Only the message and the one-message look at its connection are read, never the connection's messages.
        assertEquals(listOf<Triple<String, String?, Int?>>(Triple("r1:12", "end", EntryModel.MESSAGE_WINDOW), Triple("r1:9", null, 1)), a.entryCalls)
    }

    @Test
    fun `a message whose connection cannot be read still opens, with the socket's name from the message`() {
        val a = socketApi(listOf(message(1, "one")))
        a.details.remove("r1:9")
        a.entries = a.entries.filter { it.id != "r1:9" }
        val v = EntryModel.load(a, "r1:11", utc)
        assertTrue(v.isMessage)
        assertEquals("r1:9", v.connectionId)
        assertEquals("WS /live/prices", v.connectionLabel, "no state when the connection is gone")
    }

    @Test
    fun `a sent message says Sent and its arrow`() {
        val out = message(3, "hi").copy(direction = Direction.OUT)
        val a = socketApi(listOf(out))
        val v = EntryModel.load(a, "r1:13", utc)
        assertEquals("Sent", v.overview.first { it.name == "Direction" }.value)
        assertEquals("↑ Sent", v.title)
    }

    // ---- Odd messages must open (a crash was reported right after tapping a message row on a phone)

    private fun odd(payload: BodyInfo, opcode: MessageOpcode = MessageOpcode.TEXT, url: String? = "wss://example.org/live/prices") =
        WsMessageEntry("r1:15", "r1", 1_766_580_001_005, "okhttp3-ws", connectionId = "r1:9", url = url, direction = Direction.IN, opcode = opcode, payload = payload)

    @Test
    fun `a binary message opens`() {
        val a = FakeNetworkApi(listOf<io.yamsergey.dta.protocol.network.NetworkEntry>(ws, odd(BodyInfo(BodyPart.MESSAGE, 2048, completeness = Completeness.COMPLETE, binary = true), MessageOpcode.BINARY)))
        val v = EntryModel.load(a, "r1:15", utc)
        assertTrue(v.isMessage)
        assertEquals("binary", v.overview.first { it.name == "Type" }.value)
    }

    @Test
    fun `an empty message and one with no preview open`() {
        val a = FakeNetworkApi(listOf<io.yamsergey.dta.protocol.network.NetworkEntry>(ws, odd(BodyInfo(BodyPart.MESSAGE, 0, completeness = Completeness.COMPLETE))))
        assertEquals("0 B", EntryModel.load(a, "r1:15", utc).overview.first { it.name == "Size" }.value)
    }

    @Test
    fun `a huge message, a message with no url and a connection that is gone all open`() {
        val a = FakeNetworkApi(listOf<io.yamsergey.dta.protocol.network.NetworkEntry>(odd(BodyInfo(BodyPart.MESSAGE, 900_000_000, completeness = Completeness.TRUNCATED, completenessReason = "the per-body bound was hit", preview = "x".repeat(50_000)), url = null)))
        val v = EntryModel.load(a, "r1:15", utc)
        assertEquals("r1:9", v.connectionId)
        assertEquals("WS r1:9", v.connectionLabel, "no url and no connection: its id")
    }

    @Test
    fun `a message of a text that is not JSON opens with no format rows`() {
        val a = FakeNetworkApi(listOf<io.yamsergey.dta.protocol.network.NetworkEntry>(ws, odd(BodyInfo(BodyPart.MESSAGE, 9, completeness = Completeness.COMPLETE, preview = "not json!!"))))
        assertTrue(EntryModel.load(a, "r1:15", utc).isMessage)
    }
    @Test
    fun `an open connection is read again with as many messages, a finished one is not`() {
        val a = socketApi(listOf(message(1, "one")))
        a.details["r1:9"] = NetworkEntryDetail(ws.copy(state = WsState.OPEN, messageCount = 1), messages = listOf(message(1, "one")))
        val shown = EntryModel.load(a, "r1:9", utc)
        assertTrue(EntryModel.stillGoing(shown))
        a.details["r1:9"] = NetworkEntryDetail(ws.copy(state = WsState.CLOSED, messageCount = 2), messages = listOf(message(1, "one"), message(2, "two")))
        val now = EntryModel.again(a, shown, utc)
        assertEquals("closed · 2 messages", now.subtitle)
        assertEquals(2, now.messages.size)
        assertEquals(Triple("r1:9", "end", EntryModel.MESSAGE_WINDOW), a.entryCalls.last())
        assertFalse(EntryModel.stillGoing(now))
    }

    @Test
    fun `the note counts the messages on screen and grows as Earlier shows more`() {
        val big = ws.copy(messageCount = 10300)
        val a = socketApi(listOf(message(1, "one")))
        a.details["r1:9"] = NetworkEntryDetail(big, messages = (1..400).map { message(it % 10, "m$it") }, messagesBefore = 9900)
        val v = EntryModel.load(a, "r1:9", utc)
        val window = MessageWindow(v.messages.size, null)
        assertEquals("Showing the last 50 of 10300 messages.", v.noteFor(window.range))
        repeat(3) { window.showEarlier() }
        assertEquals("Showing the last 200 of 10300 messages.", v.noteFor(window.range))
        // The app kept fewer than were counted, all loaded: a page drawn is "the last", the whole is "all it kept".
        a.details["r1:9"] = NetworkEntryDetail(big, messages = (1..80).map { message(it % 10, "m$it") })
        val kept = EntryModel.load(a, "r1:9", utc)
        val page = MessageWindow(kept.messages.size, null)
        assertEquals("Showing the last 50 of 10300 messages.", kept.noteFor(page.range))
        page.showEarlier()
        assertEquals("Showing all 80 the app kept, of 10300 messages.", kept.noteFor(page.range))
        // The screen's note is the drawn window's.
        val list = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/MessageList.kt").readText()
        assertTrue("v.noteFor(window.range)" in list)
    }

    @Test
    fun `rows hidden on both sides of the drawn ones are counted, not said to surround an opened message`() {
        val big = ws.copy(messageCount = 10300)
        val a = socketApi(listOf(message(1, "one")))
        a.details["r1:9"] = NetworkEntryDetail(big, messages = (1..400).map { message(it % 10, "m$it") }, messagesBefore = 9600, messagesTruncated = 300)
        val v = EntryModel.load(a, "r1:9", utc)
        assertEquals("Showing 200 of 10300 messages: 9800 earlier, 300 later.", v.noteFor(200 until 400))
        assertEquals("Showing 100 of 10300 messages: 9700 earlier, 500 later.", v.noteFor(100 until 200))
    }

    @Test
    fun `a connection read again, or wider, lists what rules have done since it was opened`() {
        val first = InterventionRecord(scriptId = "a1", scriptName = "Delay", rule = true, description = "delayed")
        val second = InterventionRecord(scriptId = "a2", scriptName = "Pause", rule = true, description = "held")
        val a = socketApi(listOf(message(1, "one")))
        a.details["r1:9"] = NetworkEntryDetail(ws.copy(interventions = listOf(first)), messages = listOf(message(1, "one")))
        val shown = EntryModel.load(a, "r1:9", utc)
        assertEquals(listOf("Delay: delayed"), shown.interventions)
        a.details["r1:9"] = NetworkEntryDetail(ws.copy(interventions = listOf(first, second)), messages = listOf(message(1, "one")))
        val both = listOf("Delay: delayed", "Pause: held")
        assertEquals(both, EntryModel.again(a, shown, utc).interventions)
        assertEquals(both, EntryModel.more(a, shown, utc).interventions)
    }

    @Test
    fun `a socket seen to close is read once more, and no longer`() {
        val a = socketApi(listOf(message(1, "one")))
        val open = EntryModel.load(a, "r1:9", utc)
        a.details["r1:9"] = NetworkEntryDetail(ws.copy(state = WsState.CLOSED), messages = listOf(message(1, "one")))
        val closed = EntryModel.load(a, "r1:9", utc)
        assertTrue(EntryModel.readsOn(null, open))
        assertTrue(EntryModel.readsOn(open, open))
        assertTrue(EntryModel.readsOn(open, closed), "the read that saw it close is followed by one more")
        assertFalse(EntryModel.readsOn(closed, closed))
        assertFalse(EntryModel.readsOn(null, closed), "opened closed: nothing to follow")
        // The screen asks with what it showed before the read.
        val screen = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/EntryScreen.kt").readText()
        assertTrue("EntryModel.readsOn(before, v)" in screen)
        assertTrue("watch(v)" in screen)
    }

    @Test
    fun `later messages are read around the last one, and a view read back in history is read again where it is`() {
        val big = ws.copy(messageCount = 10800)
        val a = socketApi(listOf(message(1, "one")))
        val rows = (1..4).map { message(it, "m$it") }
        a.details["r1:9"] = NetworkEntryDetail(big, messages = rows, messagesBefore = 300, messagesTruncated = 10496)
        val v = EntryModel.load(a, "r1:9", utc)
        EntryModel.more(a, v, utc, later = true)
        assertEquals(rows.last().id, a.entryCalls.last().second)
        EntryModel.again(a, v, utc)
        assertEquals(rows[2].id, a.entryCalls.last().second, "around its middle: the same window")
        assertEquals(EntryModel.MESSAGE_WINDOW, a.entryCalls.last().third)
    }

    @Test
    fun `the Messages tab offers the messages not loaded on both sides`() {
        val screen = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/EntryScreen.kt").readText()
        assertTrue("Later messages › (${'$'}{v.messagesAfter} not loaded)" in java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/MessageList.kt").readText())
        assertTrue(".wider(wider, later)" in screen)
        assertTrue(".reloaded(" in java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/SocketPage.kt").readText())
    }
}
