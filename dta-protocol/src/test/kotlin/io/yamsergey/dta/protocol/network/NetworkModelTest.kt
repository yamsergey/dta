package io.yamsergey.dta.protocol.network

import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.protocol.rpc.CapabilityStatus
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetworkModelTest {

    private val initiator = Initiator(
        thread = "main",
        site = InitiatorSite.ENQUEUE,
        frames = listOf(
            StackFrame("okhttp3.internal.connection.RealCall", "enqueue", "RealCall.kt", 160, app = false),
            StackFrame("com.example.Repo", "load", "Repo.kt", 12, app = true),
        ),
        firstAppFrame = 1,
    )

    private val http = HttpEntry(
        id = "r1-42:1", runId = "r1-42", timeMs = 1000, library = "okhttp3", initiator = initiator,
        method = "POST", url = "http://h/x?a=1", state = HttpState.COMPLETE, status = 200, durationMs = 12,
        requestHeaders = listOf(Header("Content-Type", "application/x-protobuf")),
        responseHeaders = listOf(Header("Content-Length", "2")),
        requestBody = BodyInfo(BodyPart.REQUEST, storedBytes = 4096, contentType = "application/x-protobuf", binary = true, completeness = Completeness.COMPLETE),
        responseBody = BodyInfo(BodyPart.RESPONSE, storedBytes = 2, declaredBytes = 2, contentType = "application/json", completeness = Completeness.COMPLETE, preview = "{}"),
        protocol = "http/1.1",
    )

    private val wsConnection = WsConnectionEntry(
        id = "r1-42:2", runId = "r1-42", timeMs = 1100, library = "okhttp3-ws", initiator = initiator.copy(site = InitiatorSite.CONNECT),
        url = "ws://h/ws", state = WsState.CLOSED, openedAtMs = 1105, closedAtMs = 1300, closeCode = 1000, closeReason = "bye",
        handshakeHeaders = listOf(Header("Upgrade", "websocket")), messageCount = 2,
    )

    private val wsMessage = WsMessageEntry(
        id = "r1-42:3", runId = "r1-42", timeMs = 1200, library = "okhttp3-ws", initiator = null,
        connectionId = "r1-42:2", direction = Direction.IN, opcode = MessageOpcode.BINARY,
        payload = BodyInfo(BodyPart.MESSAGE, storedBytes = 16, binary = true, completeness = Completeness.COMPLETE),
    )

    private fun roundTrip(entry: NetworkEntry): NetworkEntry =
        DtaJson.decodeFromString(NetworkEntry.serializer(), DtaJson.encodeToString(NetworkEntry.serializer(), entry))

    @Test
    fun `each entry kind round-trips with its type discriminator`() {
        for ((entry, type) in listOf(http to "http", wsConnection to "ws-connection", wsMessage to "ws-message")) {
            val json = DtaJson.encodeToJsonElement(NetworkEntry.serializer(), entry).jsonObject
            assertEquals(type, json["type"]!!.jsonPrimitive.content)
            assertEquals(entry, roundTrip(entry))
        }
    }

    @Test
    fun `enums use their wire names`() {
        val json = DtaJson.encodeToString(NetworkEntry.serializer(), http.copy(state = HttpState.PROCESS_ENDED))
        assertTrue("\"process-ended\"" in json, json)
        assertTrue("\"enqueue\"" in json, json)
        val message = DtaJson.encodeToString(NetworkEntry.serializer(), wsMessage)
        assertTrue("\"direction\":\"in\"" in message && "\"opcode\":\"binary\"" in message, message)
    }

    @Test
    fun `absent optionals are omitted, not null`() {
        val json = DtaJson.encodeToString(NetworkEntry.serializer(), wsMessage)
        assertFalse("null" in json, json)
        assertFalse("initiator" in json, json)
    }

    @Test
    fun `every completeness value round-trips and non-complete requires a reason`() {
        for (c in Completeness.entries) {
            val body = BodyInfo(BodyPart.RESPONSE, storedBytes = 1, completeness = c, completenessReason = if (c == Completeness.COMPLETE) null else "why")
            assertEquals(body, DtaJson.decodeFromString(BodyInfo.serializer(), DtaJson.encodeToString(BodyInfo.serializer(), body)))
        }
        assertEquals(
            listOf("complete", "truncated", "partially-observed", "omitted", "dropped", "not-read"),
            Completeness.entries.map { DtaJson.encodeToJsonElement(Completeness.serializer(), it).jsonPrimitive.content },
        )
        assertFailsWith<IllegalArgumentException> { BodyInfo(BodyPart.RESPONSE, storedBytes = 1, completeness = Completeness.TRUNCATED) }
    }

    @Test
    fun `a body the app did not read is not a capture gap`() {
        // Feature 023: DTA saw everything the app saw; nothing marks it.
        assertEquals(listOf(Completeness.TRUNCATED, Completeness.PARTIALLY_OBSERVED, Completeness.OMITTED, Completeness.DROPPED),
            Completeness.entries.filter { it.isGap })
    }

    @Test
    fun `initiator states its absence instead of being empty`() {
        val missing = Initiator(thread = "OkHttp Dispatcher", site = InitiatorSite.CALL, missing = "call was not seen at enqueue")
        assertEquals(missing, DtaJson.decodeFromString(Initiator.serializer(), DtaJson.encodeToString(Initiator.serializer(), missing)))
        assertFailsWith<IllegalArgumentException> { Initiator(thread = "t", site = InitiatorSite.CALL) }
    }

    @Test
    fun `summary drops headers but keeps body infos`() {
        val summary = http.summary() as HttpEntry
        assertNull(summary.requestHeaders)
        assertNull(summary.responseHeaders)
        assertEquals(http.requestBody, summary.requestBody)
        assertNull((wsConnection.summary() as WsConnectionEntry).handshakeHeaders)
        assertEquals(wsMessage, wsMessage.summary())
    }

    @Test
    fun `page, coverage, runs and redaction round-trip`() {
        val page = NetworkPage(
            entries = listOf(http.summary(), wsConnection.summary(), wsMessage),
            matches = mapOf("r1-42:1" to listOf(MatchLocation.REQUEST_BODY, MatchLocation.URL)),
            next = "r1-42:3",
            coverage = Coverage(
                searched = 7, stored = 7, earliestMs = 1000, evicted = 3, dropped = 1, persisted = true,
                runs = listOf(
                    ProcessRun("r0-41", pid = 41, startedAtMs = 10, endedAtMs = 900, ended = RunEnd.PROCESS_ENDED),
                    ProcessRun("r1-42", pid = 42, startedAtMs = 950),
                ),
                notSearched = listOf("binary bodies (1)"),
                clearedAtMs = 5,
            ),
            redaction = RedactionInfo(masked = listOf(MaskedLocation("entry r1-42:1 request.header Authorization", "0123456789ab", 6)), withheld = listOf("entry r1-42:1 request body (binary)")),
        )
        val json = DtaJson.encodeToString(NetworkPage.serializer(), page)
        assertTrue("\"request-body\"" in json && "\"process-ended\"" in json, json)
        assertEquals(page, DtaJson.decodeFromString(NetworkPage.serializer(), json))
    }

    @Test
    fun `entry detail carries a connection's messages`() {
        val detail = NetworkEntryDetail(entry = wsConnection, messages = listOf(wsMessage), messagesTruncated = 3)
        assertEquals(detail, DtaJson.decodeFromString(NetworkEntryDetail.serializer(), DtaJson.encodeToString(NetworkEntryDetail.serializer(), detail)))
    }

    @Test
    fun `network capability carries libraries and bounds, old capabilities stay compatible`() {
        val status = CapabilityStatus(
            "network", CapabilityStatus.Status.DEGRADED, "okhttp3 hook failed",
            libraries = listOf(
                LibraryStatus("okhttp3", CapabilityStatus.Status.UNAVAILABLE, "RetransformClasses: JVMTI_ERROR_INTERNAL"),
                LibraryStatus("urlconnection", CapabilityStatus.Status.AVAILABLE),
            ),
            bounds = NetworkBounds(historyBytes = 104_857_600, bodyBytes = 33_554_432),
        )
        assertEquals(status, DtaJson.decodeFromString(CapabilityStatus.serializer(), DtaJson.encodeToString(CapabilityStatus.serializer(), status)))

        val old = DtaJson.decodeFromString(CapabilityStatus.serializer(), """{"name":"channel","status":"available"}""")
        assertNull(old.libraries)
        assertNull(old.bounds)
        assertFalse("libraries" in DtaJson.encodeToString(CapabilityStatus.serializer(), old))
    }

    @Test
    fun `entry event round-trips`() {
        val event = NetworkEntryEvent(entry = http.summary(), change = EntryChange.UPDATED)
        val json = DtaJson.encodeToString(NetworkEntryEvent.serializer(), event)
        assertTrue("\"change\":\"updated\"" in json, json)
        assertEquals(event, DtaJson.decodeFromString(NetworkEntryEvent.serializer(), json))
    }

    @Test
    fun `degradation vocabulary has the eight network codes`() {
        assertEquals(
            listOf(
                "network-hooks-unavailable", "network-library-unavailable", "network-history-evicted",
                "network-history-not-persisted", "network-events-dropped", "network-initiator-missing",
                "network-body-incomplete", "network-redaction-withheld",
            ),
            listOf(
                DegradationCodes.NETWORK_HOOKS_UNAVAILABLE, DegradationCodes.NETWORK_LIBRARY_UNAVAILABLE,
                DegradationCodes.NETWORK_HISTORY_EVICTED, DegradationCodes.NETWORK_HISTORY_NOT_PERSISTED,
                DegradationCodes.NETWORK_EVENTS_DROPPED, DegradationCodes.NETWORK_INITIATOR_MISSING,
                DegradationCodes.NETWORK_BODY_INCOMPLETE, DegradationCodes.NETWORK_REDACTION_WITHHELD,
            ),
        )
    }

    // ---- feature 005: intervention ----

    private val record = InterventionRecord(
        scriptId = "a1b2c3d4e5f6",
        handlers = listOf(ScriptHandler.REQUEST, ScriptHandler.RESPONSE),
        changed = listOf(ChangedField.HEADERS, ChangedField.BODY, ChangedField.STATUS),
        delayMs = 2000, scriptMs = 3, throttleBytesPerSecond = 102_400,
    )

    @Test
    fun `intervention record, app-side snapshots and parts round-trip with wire names`() {
        val changed = http.copy(
            interventions = listOf(record),
            appRequest = HttpRequestSnapshot("http://h/x", "POST", listOf(Header("A", "b")),
                BodyInfo(BodyPart.APP_REQUEST, 3, completeness = Completeness.COMPLETE)),
            appResponse = HttpResponseSnapshot(200, emptyList(), BodyInfo(BodyPart.APP_RESPONSE, 7, completeness = Completeness.COMPLETE)),
        )
        assertEquals(changed, roundTrip(changed))
        val json = DtaJson.encodeToString(NetworkEntry.serializer(), changed)
        for (wire in listOf("\"request\"", "\"response\"", "\"headers\"", "\"status\"", "\"app-request\"", "\"app-response\"")) {
            assertTrue(wire in json, "$wire in $json")
        }
        val message = wsMessage.copy(interventions = listOf(InterventionRecord("id", dropped = true)), appPayload = BodyInfo(BodyPart.APP_MESSAGE, 2, completeness = Completeness.COMPLETE))
        assertEquals(message, roundTrip(message))
        assertTrue("\"app-message\"" in DtaJson.encodeToString(NetworkEntry.serializer(), message))
        assertEquals(
            listOf("request", "response", "ws-send", "ws-receive", "timer"),
            ScriptHandler.entries.map { DtaJson.encodeToJsonElement(ScriptHandler.serializer(), it).jsonPrimitive.content },
        )
    }

    @Test
    fun `untouched entries carry no intervention`() {
        val json = DtaJson.encodeToString(NetworkEntry.serializer(), http)
        assertFalse("interventions" in json || "appRequest" in json, json)
    }

    @Test
    fun `summary keeps the intervention and drops snapshot headers`() {
        val changed = http.copy(interventions = listOf(record), appRequest = HttpRequestSnapshot("u", "GET", listOf(Header("A", "b"))))
        val summary = changed.summary() as HttpEntry
        assertEquals(listOf(record), summary.interventions)
        assertEquals(emptyList(), summary.appRequest!!.headers)
    }

    @Test
    fun `script info, list, log page and capability script round-trip`() {
        val info = ScriptInfo(id = "a1b2c3d4e5f6", name = "slow auth", origin = ScriptOrigin.RULE, enabled = false, installedAtMs = 5, persisted = true,
            source = "function onRequest(r){}", handlers = listOf(ScriptHandler.REQUEST), invocations = 3, changes = 1, errors = 0)
        assertEquals(info, DtaJson.decodeFromString(ScriptInfo.serializer(), DtaJson.encodeToString(ScriptInfo.serializer(), info)))
        assertTrue("\"origin\":\"rule\"" in DtaJson.encodeToString(ScriptInfo.serializer(), info))
        val list = ScriptList(listOf(info), listOf(info.id))
        assertEquals(list, DtaJson.decodeFromString(ScriptList.serializer(), DtaJson.encodeToString(ScriptList.serializer(), list)))
        val event = ScriptsChanged(listOf(info))
        assertEquals(event, DtaJson.decodeFromString(ScriptsChanged.serializer(), DtaJson.encodeToString(ScriptsChanged.serializer(), event)))
        assertEquals("network.script.changed", ScriptEvents.CHANGED)
        val page = ScriptLogPage(lines = listOf(ScriptLogLine(4, 10, ScriptLogLevel.ERROR, ScriptHandler.REQUEST, "r1-1:2", "TypeError", scriptId = "a1b2c3d4e5f6")), next = 5, skipped = 2)
        val pageJson = DtaJson.encodeToString(ScriptLogPage.serializer(), page)
        assertTrue("\"error\"" in pageJson, pageJson)
        assertEquals(page, DtaJson.decodeFromString(ScriptLogPage.serializer(), pageJson))
        val cap = CapabilityStatus("network", CapabilityStatus.Status.AVAILABLE, script = ScriptSummary(2, 1, ids = listOf("a1b2c3d4e5f6")))
        assertEquals(cap, DtaJson.decodeFromString(CapabilityStatus.serializer(), DtaJson.encodeToString(CapabilityStatus.serializer(), cap)))
        assertEquals(4, io.yamsergey.dta.protocol.rpc.PROTOCOL_VERSION)
    }

    @Test
    fun `script degradation codes`() {
        assertEquals("network-script-unavailable", DegradationCodes.NETWORK_SCRIPT_UNAVAILABLE)
        assertEquals("network-script-not-persisted", DegradationCodes.NETWORK_SCRIPT_NOT_PERSISTED)
    }

    @Test
    fun `a library status carries its events not captured, and old JSON without them still reads`() {
        val status = LibraryStatus(
            "okhttp3-ws", io.yamsergey.dta.protocol.rpc.CapabilityStatus.Status.DEGRADED, "failures is not captured",
            notCaptured = listOf("failures"), captured = listOf("connections"), detail = "RetransformClasses: X",
        )
        val json = io.yamsergey.dta.protocol.rpc.DtaJson.encodeToString(LibraryStatus.serializer(), status)
        kotlin.test.assertEquals(status, io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromString(LibraryStatus.serializer(), json))
        val old = io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromString(LibraryStatus.serializer(), """{"name":"okhttp3","status":"available"}""")
        kotlin.test.assertEquals(null, old.notCaptured)
    }

    // ---- feature 020: pushed messages ----

    @Test
    fun `a pushed message carries its marker with wire names`() {
        val pushed = wsMessage.copy(
            opcode = MessageOpcode.TEXT,
            injected = WsInjection(InjectionSource.SCRIPT, scriptId = "3fa2", handler = ScriptHandler.TIMER, delivery = InjectionDelivery.READING_THREAD, waitedMs = 12),
        )
        val json = DtaJson.encodeToString(NetworkEntry.serializer(), pushed)
        assertTrue("\"injected\":{\"by\":\"script\",\"scriptId\":\"3fa2\",\"handler\":\"timer\",\"delivery\":\"reading-thread\",\"waitedMs\":12}" in json, json)
        assertEquals(pushed, roundTrip(pushed))
        val client = WsInjection(InjectionSource.CLIENT, delivery = InjectionDelivery.DTA_THREAD, waitedMs = 1000)
        assertEquals("""{"by":"client","delivery":"dta-thread","waitedMs":1000}""", DtaJson.encodeToString(WsInjection.serializer(), client))
        assertFalse("injected" in DtaJson.encodeToString(NetworkEntry.serializer(), wsMessage), "absent when not pushed")
    }

    @Test
    fun `push result round-trips`() {
        val result = WsPushResult(entryId = "r1-42:9", connectionId = "r1-42:2", delivery = InjectionDelivery.DTA_THREAD, waitedMs = 1000, listenerError = "IllegalStateException: boom")
        assertEquals(result, DtaJson.decodeFromString(WsPushResult.serializer(), DtaJson.encodeToString(WsPushResult.serializer(), result)))
    }
}
