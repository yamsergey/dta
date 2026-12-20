package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.client.DaemonCallException
import io.yamsergey.dta.client.DaemonClient
import io.yamsergey.dta.client.DaemonGoneException
import io.yamsergey.dta.protocol.network.EntryChange
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkEntryEvent
import io.yamsergey.dta.protocol.ops.AdbInfo
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.ops.DaemonStatus
import io.yamsergey.dta.protocol.ops.VersionIdentity
import io.yamsergey.dta.protocol.rpc.ErrorCodes
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DaemonServerTest {
    private val identity = VersionIdentity("0.1.0", "2026-10-28T10:00:00Z", 1)
    private val home = Files.createTempDirectory("dta-server").toFile()
    private val state = StateFile(java.io.File(home, "daemon"))
    private val fake = FakeOperations()
    private val agents = io.yamsergey.dta.daemon.AgentSettings.inMemory(true)
    private val stopped = AtomicReference<String?>()
    private val server: DaemonServer = DaemonServer(
        identity, state, OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = agents), fake, Selector(fake::devices, fake::apps),
        status = { clients -> DaemonStatus(identity, 1, 5, home.path, AdbInfo("/fake/adb", true), clients, fake.devices(), emptyList()) },
        onStop = { reason -> stopped.set(reason); serverStop(reason) },
        subscriberBuffer = 4,
    ).also { it.start() }

    private fun serverStop(reason: String) = server.stop(reason)

    @AfterTest
    fun tearDown() = server.stop(null)

    private fun connect(kind: ClientKind = ClientKind.CLI, id: VersionIdentity = identity) =
        runBlocking { DaemonClient.connect(server.port, state.token()!!, kind, id) }

    @Test
    fun `state file and owner-only token`() {
        val s = assertNotNull(state.read())
        assertEquals(server.port, s.port)
        assertEquals("0.1.0", s.version)
        val perms = Files.getPosixFilePermissions(state.tokenFile.toPath())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms)
    }

    @Test
    fun `upgrade without the token is refused`() {
        val e = assertFailsWith<CompletionException> {
            HttpClient.newHttpClient().newWebSocketBuilder().header("Authorization", "Bearer wrong")
                .buildAsync(URI("ws://127.0.0.1:${server.port}/"), object : WebSocket.Listener {}).join()
        }
        assertTrue("401" in e.toString() || "Unauthorized" in e.toString() || "handshake" in e.toString().lowercase(), e.toString())
    }

    @Test
    fun `hello returns the daemon identity and calls carry the selection`() = runBlocking<Unit> {
        val client = connect()
        assertEquals(identity, client.daemon.identity)
        val selected = client.call("network.clear")
        assertEquals("emulator-5554", selected.selection!!.device)
        assertEquals(3, selected.result.jsonObject["clearedEntries"]!!.jsonPrimitive.content.toInt())
        val e = assertFailsWith<DaemonCallException> { client.call("network.teleport") }
        assertEquals(ErrorCodes.METHOD_NOT_FOUND, e.code)
        client.close()
    }

    @Test
    fun `status lists the connected clients`() = runBlocking<Unit> {
        val cli = connect(ClientKind.CLI)
        val mcp = connect(ClientKind.MCP)
        val status = cli.call("daemon.status").result.jsonObject
        assertEquals(setOf("cli", "mcp"), status["clients"]!!.jsonArray.map { it.jsonObject["kind"]!!.jsonPrimitive.content }.toSet())
        cli.close(); mcp.close()
    }

    private fun entry(n: Int) = NetworkEntryEvent(
        HttpEntry("r1-1:$n", "r1-1", n.toLong(), "okhttp3", method = "GET", url = "https://api.example.com/$n", state = HttpState.COMPLETE, status = 200),
        EntryChange.CREATED,
    )

    @Test
    fun `each subscriber gets the events, filtered`() = runBlocking<Unit> {
        val a = connect()
        val b = connect()
        val fromA = async { withTimeout(5_000) { a.networkEvents(buildJsonObject { put("url", "/2") }).take(2).toList() } }
        val fromB = async { withTimeout(5_000) { b.networkEvents(JsonObject(emptyMap())).take(3).toList() } }
        delay(300)
        (1..2).forEach { fake.events.emit(entry(it)) }
        val first = fromA.await()
        assertTrue(first[0].containsKey("selection"))
        assertEquals("r1-1:2", first[1]["event"]!!.jsonObject["entry"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(listOf("r1-1:1", "r1-1:2"), fromB.await().drop(1).map { it["event"]!!.jsonObject["entry"]!!.jsonObject["id"]!!.jsonPrimitive.content })
        a.close(); b.close()
    }

    private fun message(n: Int, text: String, stored: Long = text.length.toLong()) = NetworkEntryEvent(
        io.yamsergey.dta.protocol.network.WsMessageEntry(
            "r1-1:$n", "r1-1", n.toLong(), "okhttp3-ws", connectionId = "r1-1:0",
            direction = io.yamsergey.dta.protocol.network.Direction.IN, opcode = io.yamsergey.dta.protocol.network.MessageOpcode.TEXT,
            payload = io.yamsergey.dta.protocol.network.BodyInfo(
                io.yamsergey.dta.protocol.network.BodyPart.MESSAGE, storedBytes = stored,
                completeness = io.yamsergey.dta.protocol.network.Completeness.COMPLETE, preview = text,
            ),
        ),
        EntryChange.CREATED,
    )

    @Test
    fun `body filters apply to live messages by their whole preview, an undecided body is passed marked`() = runBlocking<Unit> {
        val drop = connect()
        val keep = connect()
        fun id(o: JsonObject) = o["event"]!!.jsonObject["entry"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val dropped = async { withTimeout(5_000) { drop.networkEvents(buildJsonObject { put("q", "-body:echo") }).take(3).toList() } }
        val kept = async { withTimeout(5_000) { keep.networkEvents(buildJsonObject { put("q", "body:/echo \\d+/") }).take(3).toList() } }
        delay(300)
        fake.events.emit(message(1, "echo 1"))
        fake.events.emit(message(2, "tick"))
        fake.events.emit(message(3, "echo 3"))
        fake.events.emit(message(4, "tick", stored = 4_000))
        val d = dropped.await().drop(1)
        assertEquals(listOf("r1-1:2", "r1-1:4"), d.map(::id))
        assertNull(d[0]["bodyFilterUnchecked"])
        assertEquals("true", d[1]["bodyFilterUnchecked"]!!.jsonPrimitive.content)
        val k = kept.await().drop(1)
        assertEquals(listOf("r1-1:1", "r1-1:3"), k.map(::id))
        drop.close(); keep.close()
    }

    /** 072: a watch of an agent kind (here cli) gets entries masked like network.list, and matches the redacted text; the plugin's own watch never does. */
    @Test
    fun `a redacted watch masks every event and matches body patterns against the redacted text`() = runBlocking<Unit> {
        val watcher = connect()
        val patterned = connect()
        val got = async { withTimeout(5_000) { watcher.networkEvents(JsonObject(emptyMap())).take(3).toList() } }
        val matched = async { withTimeout(5_000) { patterned.networkEvents(buildJsonObject { put("q", "body:/SEED-TOKEN|visible/") }).take(2).toList() } }
        delay(300)
        val secret = HttpEntry(
            "r1-1:1", "r1-1", 1, "okhttp3", method = "POST", url = "https://api.example.com/p?page=2&access_token=SEED-QUERY-123", state = HttpState.COMPLETE, status = 200,
            requestHeaders = listOf(io.yamsergey.dta.protocol.network.Header("Authorization", "Bearer SEED-AUTH-456")),
        )
        fake.events.emit(NetworkEntryEvent(secret, EntryChange.CREATED))
        fake.events.emit(message(2, """{"token":"SEED-TOKEN-abc"}"""))
        fake.events.emit(message(3, """{"name":"visible"}"""))
        val events = got.await().drop(1)
        val text = events.joinToString("\n") { it.toString() }
        assertFalse(listOf("SEED-QUERY-123", "SEED-AUTH-456", "SEED-TOKEN-abc").any { it in text }, text)
        assertTrue("page=2" in text && "Authorization" in text, "the rest stays: $text")
        assertTrue(events.all { it["redaction"] != null }, "every redacted event says so: $text")
        val m = matched.await().drop(1)
        assertEquals(listOf("r1-1:3"), m.map { it["event"]!!.jsonObject["entry"]!!.jsonObject["id"]!!.jsonPrimitive.content }, "a masked value is not matched")
        watcher.close(); patterned.close()
    }

    /** Decision 2026-11-22 (3), 072: an agent's timeline watch sends events masked as timeline.events masks them; the plugin's never. */
    @Test
    fun `an agent's timeline watch masks its events, the plugin's does not`() = runBlocking<Unit> {
        fake.timelineEvents = listOf(io.yamsergey.dta.protocol.timeline.TimelineEvent("7:6", 6, 6, 6, "network", "network/failed", title = "POST /login failed: token=SEED-TW1"))
        val watcher = connect()
        val redacted = withTimeout(5_000) { watcher.timelineEvents(JsonObject(emptyMap())).take(2).toList() }.last()
        assertFalse("SEED-TW1" in redacted.toString(), redacted.toString())
        assertNotNull(redacted["redaction"], "the event says it is redacted")
        val ide = connect(ClientKind.IDE)
        val plain = withTimeout(5_000) { ide.timelineEvents(JsonObject(emptyMap())).take(2).toList() }.last()
        assertTrue("SEED-TW1" in plain.toString(), "twin: the plugin's own watch is whole")
        assertNull(plain["redaction"])
        watcher.close(); ide.close()
    }

    /** 072: a live watch follows the setting on its next event, both ways, and says when it is off. */
    @Test
    fun `a live watch follows a setting change on its next event`() = runBlocking<Unit> {
        val watcher = connect(ClientKind.MCP)
        val got = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val job = launch { watcher.networkEvents(JsonObject(emptyMap())).collect { got += it } }
        delay(300)
        fun secret(n: Int) = NetworkEntryEvent(
            HttpEntry("r1-1:$n", "r1-1", n.toLong(), "okhttp3", method = "GET", url = "https://h/p?access_token=SEED-LIVE-$n", state = HttpState.COMPLETE, status = 200),
            EntryChange.CREATED,
        )
        suspend fun next(n: Int): String { fake.events.emit(secret(n)); withTimeout(5_000) { while (got.none { "r1-1:$n" in it.toString() }) delay(20) }; return got.last { "r1-1:$n" in it.toString() }.toString() }
        assertFalse("SEED-LIVE-1" in next(1), "on: masked")
        agents.setRedaction(false)
        val off = next(2)
        assertTrue("SEED-LIVE-2" in off, "off: the next event is whole")
        assertTrue("\"applied\":false" in off && "\"forAgents\":true" in off, "and says the setting is off: $off")
        agents.setRedaction(true)
        assertFalse("SEED-LIVE-3" in next(3), "on again: masked again")
        job.cancel(); watcher.close()
    }

    @Test
    fun `a watch with history=current first replays the running process, then follows it, losing nothing`() = runBlocking<Unit> {
        val pending = HttpEntry("r1-1:2", "r1-1", 2, "okhttp3", method = "GET", url = "https://api.example.com/2", state = HttpState.PENDING)
        fake.history = listOf(entry(1).entry, pending)
        // Traffic between the subscription and the snapshot: the snapshot already has entry 1 as is.
        // The watch subscribes before it reads the history: once the history is read, a live event reaches it.
        val historyRead = kotlinx.coroutines.CompletableDeferred<Unit>()
        fake.duringHistory = { fake.events.emit(entry(1)); fake.events.emit(entry(3)); historyRead.complete(Unit) }
        val watcher = connect()
        val got = async { withTimeout(5_000) { watcher.networkEvents(buildJsonObject { put("history", "current") }).take(5).toList() } }
        withTimeout(5_000) { historyRead.await() }
        fake.events.emit(entry(2)) // the pending one completes
        fun id(o: JsonObject) = o["event"]!!.jsonObject["entry"]!!.jsonObject["id"]!!.jsonPrimitive.content
        fun state(o: JsonObject) = o["event"]!!.jsonObject["entry"]!!.jsonObject["state"]!!.jsonPrimitive.content
        val events = got.await().drop(1)
        assertEquals(listOf("r1-1:1", "r1-1:2", "r1-1:3", "r1-1:2"), events.map(::id), "history in order, the unchanged repeat of 1 skipped, 3 kept")
        assertEquals(listOf("pending", "complete"), events.filter { id(it) == "r1-1:2" }.map(::state))
        watcher.close()
    }

    @Test
    fun `a clear by any client reaches every watch of that app`() = runBlocking<Unit> {
        val watcher = connect()
        val clearer = connect(ClientKind.MCP)
        val got = async { withTimeout(5_000) { watcher.networkEvents(JsonObject(emptyMap())).take(2).toList() } }
        delay(300)
        clearer.call("network.clear")
        val cleared = got.await()[1]
        assertEquals("emulator-5554", cleared["device"]!!.jsonPrimitive.content)
        assertEquals("3", cleared["cleared"]!!.jsonObject["clearedEntries"]!!.jsonPrimitive.content)
        assertEquals("mcp", cleared["by"]!!.jsonPrimitive.content)
        watcher.close(); clearer.close()
    }

    @Test
    fun `stop tells clients why and removes the state file`() = runBlocking<Unit> {
        val watcher = connect()
        val stopper = connect()
        val events = async {
            runCatching { withTimeout(5_000) { watcher.networkEvents(JsonObject(emptyMap())).collect { } } }.exceptionOrNull()
        }
        delay(300)
        stopper.call("daemon.stop")
        val error = events.await()
        assertTrue(error is DaemonGoneException, "$error")
        assertTrue("stopped" in error.message!!, error.message)
        withTimeout(3_000) { while (state.stateFile.exists()) delay(50) }
        assertNotNull(stopped.get())
    }

    @Test
    fun `only a newer client may replace the daemon`() = runBlocking<Unit> {
        val older = connect(id = identity.copy(build = "2026-10-27T10:00:00Z"))
        val e = assertFailsWith<DaemonCallException> { older.request("daemon.replace", DaemonClient.replaceParams(older.daemon.identity.copy(build = "2026-10-27T10:00:00Z"))) }
        assertEquals(ErrorCodes.VERSION_INCOMPATIBLE, e.code)
        assertNull(stopped.get())

        val bystander = connect()
        val gone = async { runCatching { withTimeout(5_000) { bystander.allEvents.first { it.name == "daemon.replaced" } } }.getOrNull() }
        delay(200)
        val newer = identity.copy(build = "2026-10-29T10:00:00Z")
        val replacer = connect(id = newer)
        replacer.request("daemon.replace", DaemonClient.replaceParams(newer))
        assertNotNull(gone.await())
        withTimeout(3_000) { while (stopped.get() == null) delay(50) }
        assertTrue("replaced" in stopped.get()!!)
        // onStop records the reason before stop() finishes removing the state file.
        withTimeout(3_000) { while (state.stateFile.exists()) delay(50) }
        assertFalse(state.stateFile.exists())
    }

    /** D-065: a replaced daemon then stops (daemon.stopping follows daemon.replaced); the connection ended by the replacement. */
    @Test
    fun `a replacement stays what ended a connection though the stop follows it`() = runBlocking<Unit> {
        val bystander = connect(ClientKind.IDE)
        val newer = identity.copy(build = "2026-10-29T10:00:00Z")
        connect(id = newer).request("daemon.replace", DaemonClient.replaceParams(newer))
        withTimeout(3_000) { bystander.awaitGone() }
        withTimeout(3_000) { while (state.stateFile.exists()) delay(50) }
        delay(300)
        assertEquals("daemon.replaced", bystander.endedBy?.name, "${bystander.goneReason}")
    }

    @Test
    fun `one client may send from many coroutines at once`() = runBlocking<Unit> {
        val client = connect()
        val results = (1..50).map { async(kotlinx.coroutines.Dispatchers.IO) { client.call("devices.list") } }.map { it.await() }
        assertEquals(50, results.size)
        client.close()
    }

    // --- 077 A4: the client key (research R1) ---

    private fun agentSession(id: String) = buildJsonObject { put(io.yamsergey.dta.protocol.ops.RequestFields.AGENT_SESSION, id) }

    private fun keys() = server.captures.keys()

    private fun awaitKeys(what: String, expected: Set<ClientKey>) {
        val deadline = System.currentTimeMillis() + 5_000
        while (keys() != expected && System.currentTimeMillis() < deadline) Thread.sleep(25)
        assertEquals(expected, keys(), what)
    }

    @Test
    fun `077 each request is keyed by its connection's kind, MCP-HTTP sessions are separate and CLI commands share one`() = runBlocking<Unit> {
        val ide = connect(ClientKind.IDE)
        val mcp = connect(ClientKind.MCP)
        val http = connect(ClientKind.MCP_HTTP)
        val cliA = connect(ClientKind.CLI)
        val cliB = connect(ClientKind.CLI)
        ide.call("network.clear")
        mcp.call("network.clear")
        http.call("network.clear", agentSession("s1"))
        http.call("network.clear", agentSession("s2"))
        http.call("network.clear", agentSession("s1"))
        cliA.call("network.clear")
        cliB.call("network.clear")
        val byKind = keys().groupBy { it.kind }
        assertEquals(1, byKind[ClientKind.IDE]!!.size)
        assertEquals(1, byKind[ClientKind.MCP]!!.size)
        assertEquals(setOf("s1", "s2"), byKind[ClientKind.MCP_HTTP]!!.map { it.agentSession }.toSet())
        assertEquals(1, byKind[ClientKind.MCP_HTTP]!!.map { it.connection }.toSet().size, "both sessions came over one connection")
        assertEquals(listOf(ClientKey(ClientKind.CLI, null, null)), byKind[ClientKind.CLI])
        listOf(ide, mcp, http, cliA, cliB).forEach { it.close() }
    }

    @Test
    fun `077 the hidden session field is not a parameter of the operation`() = runBlocking<Unit> {
        val http = connect(ClientKind.MCP_HTTP)
        // network.clear validates its params: a hidden field that reached the handler as a param would be invalid.
        assertEquals(3, http.call("network.clear", agentSession("s1")).result.jsonObject["clearedEntries"]!!.jsonPrimitive.content.toInt())
        http.close()
    }

    @Test
    fun `077 a closed connection drops its keys, the CLI key stays, an ended MCP session drops only its own`() = runBlocking<Unit> {
        val ide = connect(ClientKind.IDE)
        val http = connect(ClientKind.MCP_HTTP)
        val cli = connect(ClientKind.CLI)
        ide.call("network.clear")
        http.call("network.clear", agentSession("s1"))
        http.call("network.clear", agentSession("s2"))
        cli.call("network.clear")
        assertEquals(4, keys().size)

        // The agent server reports a session that ended (its DELETE): that session's key goes, the other stays.
        http.request(
            io.yamsergey.dta.protocol.ops.DaemonMethods.CLIENT_SESSIONS,
            buildJsonObject {
                put("sessions", kotlinx.serialization.json.JsonArray(emptyList()))
                put("ended", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("s1"))))
            },
        )
        awaitKeys("s1 ended", keys().filterNot { it.agentSession == "s1" }.toSet())
        assertTrue(keys().any { it.agentSession == "s2" })

        ide.close()
        cli.close()
        http.close()
        awaitKeys("connections closed", setOf(ClientKey(ClientKind.CLI, null, null)))
    }

    @Test
    fun `077 an app process that ends drops every client's capture of it`() = runBlocking<Unit> {
        val http = connect(ClientKind.MCP_HTTP)
        http.call("network.clear", agentSession("s1"))
        val key = keys().single()
        val capture = io.yamsergey.dta.protocol.layout.LayoutCapture(io.yamsergey.dta.protocol.layout.Screen(1, 1, 1f), io.yamsergey.dta.protocol.layout.CaptureSource.SIDEKICK, emptyList())
        server.captures.put(key, "emulator-5554", "com.example.shop", capture, at = 1)
        assertNotNull(server.captures.get(key, "emulator-5554", "com.example.shop"))
        fake.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "ended", null))
        val deadline = System.currentTimeMillis() + 5_000
        while (server.captures.get(key, "emulator-5554", "com.example.shop") != null && System.currentTimeMillis() < deadline) Thread.sleep(25)
        assertNull(server.captures.get(key, "emulator-5554", "com.example.shop"))
        http.close()
    }

    @Test
    fun `077 an app connection that is lost (a restart) drops the client's capture of it, and only of that app`() = runBlocking<Unit> {
        val http = connect(ClientKind.MCP_HTTP)
        http.call("network.clear", agentSession("s1"))
        val key = keys().single()
        val capture = io.yamsergey.dta.protocol.layout.LayoutCapture(io.yamsergey.dta.protocol.layout.Screen(1, 1, 1f), io.yamsergey.dta.protocol.layout.CaptureSource.SIDEKICK, emptyList())
        server.captures.put(key, "emulator-5554", "com.example.shop", capture, at = 1)
        server.captures.put(key, "emulator-5554", "com.example.other", capture, at = 1)
        fake.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "lost", "connection lost"))
        val deadline = System.currentTimeMillis() + 5_000
        while (server.captures.get(key, "emulator-5554", "com.example.shop") != null && System.currentTimeMillis() < deadline) Thread.sleep(25)
        assertNull(server.captures.get(key, "emulator-5554", "com.example.shop"), "a lost connection drops the capture, as an ended process does")
        assertNotNull(server.captures.get(key, "emulator-5554", "com.example.other"), "another app's capture stays")
        // A state that is neither (the app connected again) takes nothing.
        fake.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.other", "connected", null))
        Thread.sleep(200)
        assertNotNull(server.captures.get(key, "emulator-5554", "com.example.other"))
        http.close()
    }

    /** 079: `paused` and `resumed` take nothing: the app lives, its captures stay. */
    @Test
    fun `079 a paused app keeps the client's capture, resumed too`() = runBlocking<Unit> {
        val http = connect(ClientKind.MCP_HTTP)
        http.call("network.clear", agentSession("s1"))
        val key = keys().single()
        val capture = io.yamsergey.dta.protocol.layout.LayoutCapture(io.yamsergey.dta.protocol.layout.Screen(1, 1, 1f), io.yamsergey.dta.protocol.layout.CaptureSource.SIDEKICK, emptyList())
        server.captures.put(key, "emulator-5554", "com.example.shop", capture, at = 1)
        // Dispatched once so the server follows app events (followAppEnds is on the first request; the clear above did it).
        for (state in listOf("paused", "resumed")) {
            fake.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", state, null))
            Thread.sleep(200)
            assertNotNull(server.captures.get(key, "emulator-5554", "com.example.shop"), state)
        }
        fake.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "ended", null))
        val deadline = System.currentTimeMillis() + 5_000
        while (server.captures.get(key, "emulator-5554", "com.example.shop") != null && System.currentTimeMillis() < deadline) Thread.sleep(25)
        assertNull(server.captures.get(key, "emulator-5554", "com.example.shop"), "ended after a pause still takes it")
        http.close()
    }
}
