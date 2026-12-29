package io.yamsergey.dta.sidekick.network

import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.Initiator
import io.yamsergey.dta.protocol.network.InitiatorSite
import io.yamsergey.dta.sidekick.network.okhttp.CallContexts
import io.yamsergey.dta.sidekick.network.okhttp.DtaInterceptor
import io.yamsergey.dta.sidekick.network.okhttp.ScriptInterceptor
import io.yamsergey.dta.sidekick.network.script.ScriptRuntime
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import io.yamsergey.dta.sidekick.network.urlconnection.TrackedHttpURLConnection
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A call a script holds (a delay or timeout rule) took that long for the app, and its entry says so (feature 081). */
class HeldDurationTest {

    @TempDir
    lateinit var dir: File

    private val server = MockWebServer().apply { start() }
    private val store by lazy { NetworkStore(StorageDir(dir), pid = 7) }
    private val recorder by lazy { NetworkRecorder(store) { _, _ -> } }
    private val scripts = ScriptRuntime()
    private val contexts = CallContexts()
    private val client by lazy {
        OkHttpClient.Builder()
            .addInterceptor(ScriptInterceptor(recorder, contexts, Initiators(), scripts, null))
            .addNetworkInterceptor(DtaInterceptor(recorder, contexts, Initiators()))
            .build()
    }

    @AfterEach
    fun close() {
        server.shutdown()
        store.close()
    }

    private fun only() = store.currentRunSnapshot().filterIsInstance<HttpEntry>().single()

    private fun okHttp() = runCatching { client.newCall(Request.Builder().url(server.url("/x")).build()).execute().use { it.body!!.string() } }

    private fun urlConnection() = runCatching {
        val raw = server.url("/x").toUrl().openConnection() as HttpURLConnection
        TrackedHttpURLConnection(raw, recorder, Initiator(thread = "main", site = InitiatorSite.CONNECT, missing = "test"), scripts) { error("not reopened") }
            .inputStream.use { it.readBytes() }
    }

    private fun assertHeld() = assertTrue((only().durationMs ?: 0) >= 600, "the wait the app saw is in the duration: ${only().durationMs} ms")

    @Test
    fun `a delayed request counts its delay`() {
        server.enqueue(MockResponse().setBody("x"))
        scripts.install("""function onRequest(req) { sleep(600); }""")
        okHttp().getOrThrow()
        assertHeld()
    }

    @Test
    fun `a request held and then dropped counts the hold`() {
        scripts.install("""function onRequest(req) { sleep(600); return drop(); }""")
        assertTrue(okHttp().exceptionOrNull() is IOException)
        assertHeld()
    }

    @Test
    fun `the same through HttpURLConnection`() {
        server.enqueue(MockResponse().setBody("x"))
        scripts.install("""function onRequest(req) { sleep(600); }""")
        urlConnection().getOrThrow()
        assertHeld()
    }

    @Test
    fun `a held and dropped HttpURLConnection counts the hold`() {
        scripts.install("""function onRequest(req) { sleep(600); return drop(); }""")
        assertTrue(urlConnection().exceptionOrNull() is IOException)
        assertHeld()
    }

    @Test
    fun `the hold belongs to the first attempt, the one that follows carries no delay`() {
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/next"))
        server.enqueue(MockResponse().setBody("x"))
        scripts.install("""function onRequest(req) { sleep(600); }""")
        okHttp().getOrThrow()
        val (first, second) = store.currentRunSnapshot().filterIsInstance<HttpEntry>().sortedBy { it.id.substringAfter(':').toInt() }
        assertTrue((first.interventions.single().delayMs ?: 0) >= 600, "${first.interventions}")
        assertTrue((first.durationMs ?: 0) >= 600)
        assertEquals(emptyList(), second.interventions, "nothing was done to the second attempt")
        assertTrue((second.durationMs ?: 0) < 600, "${second.durationMs} ms")
    }

    @Test
    fun `the retry that answers after a pooled connection the server closed carries the delay, in its duration and its mark`() {
        server.enqueue(MockResponse().setBody("warm"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("x"))
        okHttp().getOrThrow()
        scripts.install("""function onRequest(req) { description("delay (rule)"); sleep(600); }""")
        okHttp().getOrThrow()
        val (warm, stale, retried) = store.currentRunSnapshot().filterIsInstance<HttpEntry>().sortedBy { it.id.substringAfter(':').toInt() }
        assertEquals(emptyList(), warm.interventions)
        assertTrue((stale.interventions.single().delayMs ?: 0) >= 600, "the held attempt: ${stale.interventions}")
        assertEquals(200, retried.status)
        // D-363: the response the app received is this attempt's, and the app waited the delay for it.
        assertTrue((retried.durationMs ?: 0) >= 600, "${retried.durationMs} ms")
        assertTrue((retried.interventions.single().delayMs ?: 0) >= 600, "${retried.interventions}")
    }

    @Test
    fun `an attempt that follows keeps what the script changed, without the delay`() {
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/next"))
        server.enqueue(MockResponse().setBody("x"))
        scripts.install("""function onRequest(req) { sleep(600); req.headers["X-Dta"] = "1"; return req; }""")
        okHttp().getOrThrow()
        val second = store.currentRunSnapshot().filterIsInstance<HttpEntry>().maxBy { it.id.substringAfter(':').toInt() }
        assertEquals(null, second.interventions.single().delayMs)
        assertTrue(second.interventions.single().changed.isNotEmpty())
    }

    @Test
    fun `a mocked answer stays at 0`() {
        scripts.install("""function onRequest(req) { return respond({status:503, body:"no"}); }""")
        okHttp().getOrThrow()
        assertEquals(0, only().durationMs)
    }

    /** The app's own `cancel()` while a rule holds the call: what OkHttp gives without a rule, not the rule's failure. */
    private fun cancelledWhile(source: String) {
        scripts.install(source)
        val call = client.newCall(Request.Builder().url(server.url("/x")).build())
        val canceller = Thread { Thread.sleep(200); call.cancel() }.apply { start() }
        val error = runCatching { call.execute().use { it.body!!.string() } }.exceptionOrNull()
        canceller.join()
        assertEquals("java.io.IOException", error?.javaClass?.name, "$error")
        assertEquals("Canceled", error?.message)
    }

    @Test
    fun `a cancel during a hold that ends in a drop is the app's cancel`() {
        cancelledWhile("""function onRequest(req) { sleep(60000); return drop(); }""")
        assertTrue("cancelled by the app" in only().failure.orEmpty(), "${only().failure}")
    }

    @Test
    fun `a cancel during a hold that ends in an answer is the app's cancel`() {
        cancelledWhile("""function onRequest(req) { sleep(60000); return respond({status:200, body:"late"}); }""")
        assertTrue("cancelled by the app" in only().failure.orEmpty(), "${only().failure}")
    }

    @Test
    fun `a cancel during a delay is the app's cancel`() {
        server.enqueue(MockResponse().setBody("x"))
        cancelledWhile("""function onRequest(req) { sleep(60000); }""")
        assertTrue("Canceled" in only().failure.orEmpty(), "${only().failure}")
    }

    @Test
    fun `a cancel during a held response drop is the app's cancel`() {
        server.enqueue(MockResponse().setBody("x"))
        cancelledWhile("""function onResponse(res, req) { sleep(60000); return drop(); }""")
    }

    @Test
    fun `the app's call timeout during a hold ends as OkHttp's timeout`() {
        scripts.install("""function onRequest(req) { sleep(60000); return drop(); }""")
        val call = client.newBuilder().callTimeout(200, java.util.concurrent.TimeUnit.MILLISECONDS).build()
            .newCall(Request.Builder().url(server.url("/x")).build())
        val error = runCatching { call.execute() }.exceptionOrNull()
        assertTrue(error is java.io.InterruptedIOException && error.message == "timeout", "$error")
    }

    @Test
    fun `what was done to the answer is on the attempt that got it, not on the one that failed before it`() {
        server.enqueue(MockResponse().setBody("warm"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("x"))
        okHttp().getOrThrow()
        scripts.install("""function onResponse(res, req) { res.status = 201; res.headers["X-Dta"] = "1"; return res; }""")
        okHttp().getOrThrow()
        val (_, stale, retried) = store.currentRunSnapshot().filterIsInstance<HttpEntry>().sortedBy { it.id.substringAfter(':').toInt() }
        assertEquals(emptyList(), stale.interventions, "the failed attempt had no answer to change")
        assertTrue(retried.interventions.single().changed.isNotEmpty(), "${retried.interventions}")
    }

    /** The rule's own words ("timeout after 60 s") are not what happened when the app gave up first. */
    private fun assertSaysCancelled() {
        val said = only().interventions.single().description.orEmpty()
        assertTrue(said.startsWith("cancelled by the app while held by DTA network script "), said)
    }

    @Test
    fun `a cancelled call's mark says the app cancelled it, not the rule's ending`() {
        cancelledWhile("""function onRequest(req) { sleep(60000); description("timeout after 60 s (rule)"); return drop(); }""")
        assertSaysCancelled()
    }

    @Test
    fun `a HttpURLConnection whose own timeout ran out during the hold says so in its mark`() {
        scripts.install("""function onRequest(req) { sleep(60000); description("timeout after 60 s (rule)"); return drop(); }""")
        val connection = server.url("/x").toUrl().openConnection() as HttpURLConnection
        connection.readTimeout = 200
        runCatching {
            TrackedHttpURLConnection(connection, recorder, Initiator(thread = "main", site = InitiatorSite.CONNECT, missing = "test"), scripts) { error("not reopened") }
                .inputStream.use { it.readBytes() }
        }
        assertEquals(only().failure, only().interventions.single().description)
    }
}
