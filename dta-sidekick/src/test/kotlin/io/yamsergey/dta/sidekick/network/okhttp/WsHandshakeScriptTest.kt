package io.yamsergey.dta.sidekick.network.okhttp

import io.yamsergey.dta.protocol.network.ChangedField
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.sidekick.network.Initiators
import io.yamsergey.dta.sidekick.network.NetworkRecorder
import io.yamsergey.dta.sidekick.network.script.ScriptRuntime
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A script that rewrites a WebSocket handshake: the connection entry says so as an HTTP entry does. */
class WsHandshakeScriptTest {

    @TempDir
    lateinit var dir: File

    private val original = MockWebServer().apply { start() }
    private val moved = MockWebServer().apply { start() }
    private val store by lazy { NetworkStore(StorageDir(dir), pid = 7) }
    private val recorder by lazy { NetworkRecorder(store) { _, _ -> } }
    private val contexts = CallContexts()
    private val scripts = ScriptRuntime()
    private val client by lazy {
        OkHttpClient.Builder()
            .addInterceptor(ScriptInterceptor(recorder, contexts, Initiators(), scripts, null))
            .addNetworkInterceptor(DtaInterceptor(recorder, contexts, Initiators())) // OkHttp runs no network interceptor for a WebSocket handshake
            .build()
    }

    @AfterEach
    fun close() {
        original.shutdown()
        moved.shutdown()
        store.close()
    }

    private fun connect(): Pair<String, WebSocket> {
        val req = Request.Builder().url(original.url("/ws")).build()
        val id = recorder.wsStarted("okhttp3-ws", OkHttpWebSocketCapture.wsUrl(req.url.toString()), emptyList(), null)
        val open = CompletableFuture<Response>()
        val socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { open.complete(response) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { open.complete(response) }
        })
        open.get(10, TimeUnit.SECONDS)
        // What the library hook does at the handshake.
        WsHandshakeScript.apply(recorder, contexts, id, WsHandshakeScript.callOf(socket))
        return id to socket
    }

    private fun entry(id: String) = store.get(id) as WsConnectionEntry

    @Test
    fun `a rewritten handshake shows where it connected, what the app asked for and what the script did`() {
        moved.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        scripts.install("""function onRequest(req) { req.url = "${moved.url("/ws")}"; description("moved"); return req; }""")
        val (id, socket) = connect()
        socket.cancel()
        val e = entry(id)
        assertEquals("ws://${moved.hostName}:${moved.port}/ws", e.url)
        assertEquals("ws://${original.hostName}:${original.port}/ws", e.appRequest?.url)
        assertEquals(listOf(ChangedField.URL), e.interventions.firstOrNull()?.changed)
        assertEquals("moved", e.interventions.firstOrNull()?.description)
        assertEquals(1, moved.requestCount)
        assertEquals(0, original.requestCount)
    }

    @Test
    fun `without a change the connection keeps its URL and carries nothing extra`() {
        original.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        scripts.install("""function onRequest(req) { }""")
        val (id, socket) = connect()
        socket.cancel()
        val e = entry(id)
        assertEquals("ws://${original.hostName}:${original.port}/ws", e.url)
        assertNull(e.appRequest)
        assertEquals(emptyList(), e.interventions)
    }

    @Test
    fun `a handshake the script dropped names the intervention`() {
        scripts.install("""function onRequest(req) { return drop(); }""")
        val (id, socket) = connect()
        socket.cancel()
        assertTrue(entry(id).interventions.single().dropped)
    }

    @Test
    fun `the summary keeps the app's URL but not its headers`() {
        moved.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        scripts.install("""function onRequest(req) { req.url = "${moved.url("/ws")}"; return req; }""")
        val (id, socket) = connect()
        socket.cancel()
        val s = entry(id).summary() as WsConnectionEntry
        assertTrue(s.appRequest!!.headers.isEmpty())
        assertTrue(s.appRequest!!.url.contains("${original.port}"))
    }
}
