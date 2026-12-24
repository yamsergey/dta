package io.yamsergey.dta.sidekick.network.urlconnection

import io.yamsergey.dta.protocol.network.Initiator
import io.yamsergey.dta.protocol.network.InitiatorSite
import io.yamsergey.dta.sidekick.network.NetworkRecorder
import io.yamsergey.dta.sidekick.network.script.ScriptRuntime
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/** A call held by a script's sleep ends at the connection's own read timeout, as a timeout (not a drop), like a slow server would. */
class UrlConnectionHeldCallTest {

    @TempDir
    lateinit var dir: File

    private val server = MockWebServer().apply { start() }
    private val store by lazy { NetworkStore(StorageDir(dir), pid = 7) }
    private val recorder by lazy { NetworkRecorder(store) { _, _ -> } }
    private val scripts = ScriptRuntime()

    @AfterEach
    fun close() {
        server.shutdown()
        store.close()
    }

    @Test
    fun `a call held by sleep(60000) ends at the read timeout as a timeout`() {
        server.enqueue(MockResponse().setBody("x"))
        scripts.install("""function onRequest(req) { sleep(60000); description("held"); return drop(); }""")
        val raw = server.url("/held").toUrl().openConnection() as HttpURLConnection
        val conn = TrackedHttpURLConnection(raw, recorder, Initiator(thread = "main", site = InitiatorSite.CONNECT, missing = "test"), scripts) { error("not reopened") }
        conn.readTimeout = 1_000
        val started = System.nanoTime()
        try {
            conn.responseCode
            fail("the held call must fail")
        } catch (e: IOException) {
            assertTrue(e is SocketTimeoutException, "a timeout, not a drop: $e")
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms < 5_000, "the 1 s read timeout ended the call: $ms ms")
    }

    @Test
    fun `a call held with no read timeout set is held as long as the script says`() {
        server.enqueue(MockResponse().setBody("x"))
        scripts.install("""function onRequest(req) { sleep(1200); description("held"); return drop(); }""")
        val raw = server.url("/held").toUrl().openConnection() as HttpURLConnection
        val conn = TrackedHttpURLConnection(raw, recorder, Initiator(thread = "main", site = InitiatorSite.CONNECT, missing = "test"), scripts) { error("not reopened") }
        val started = System.nanoTime()
        try {
            conn.responseCode
            fail("dropped by the script")
        } catch (e: IOException) {
            assertTrue(e !is SocketTimeoutException, "a drop: $e")
        }
        assertTrue((System.nanoTime() - started) / 1_000_000 >= 1_100)
    }
}
