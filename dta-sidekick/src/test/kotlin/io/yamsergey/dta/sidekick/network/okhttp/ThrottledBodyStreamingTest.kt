package io.yamsergey.dta.sidekick.network.okhttp

import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.sidekick.network.Initiators
import io.yamsergey.dta.sidekick.network.NetworkRecorder
import io.yamsergey.dta.sidekick.network.script.ScriptRuntime
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A throttled response reaches the app progressively, at the throttled rate, not all at once after the delay (081 demo finding). */
class ThrottledBodyStreamingTest {

    @TempDir
    lateinit var dir: File

    private val server = MockWebServer().apply { start() }
    private val store by lazy { NetworkStore(StorageDir(dir), pid = 7) }
    private val recorder by lazy { NetworkRecorder(store) { _, _ -> } }
    private val contexts = CallContexts()
    private val scripts = ScriptRuntime()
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

    @Test
    fun `a throttled 20 KB body is readable in chunks, first bytes early, total about size over rate`() {
        val size = 20 * 1024
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(size) { (it % 251).toByte() })))
        scripts.install("""function onResponse(res, req) { throttle(8192); description("slow"); }""")

        val started = System.nanoTime()
        client.newCall(Request.Builder().url(server.url("/data")).build()).execute().use { response ->
            val headersMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(headersMs < 1_000, "headers must not wait for the body: $headersMs ms")
            val source = response.body!!.source()
            val buffer = Buffer()
            var firstAt = -1L
            var chunks = 0
            while (true) {
                val n = source.read(buffer, 8192)
                if (n == -1L) break
                chunks++
                if (firstAt < 0) firstAt = (System.nanoTime() - started) / 1_000_000
            }
            val totalMs = (System.nanoTime() - started) / 1_000_000
            assertEquals(size.toLong(), buffer.size)
            assertTrue(firstAt in 0..1_000, "first bytes well before the end: $firstAt ms")
            assertTrue(chunks > 3, "in several chunks: $chunks")
            assertTrue(totalMs in 2_000..4_500, "about size / rate (2.5 s): $totalMs ms")
        }
        val e = store.list(limit = 10).entries.filterIsInstance<HttpEntry>().single()
        assertEquals(Completeness.COMPLETE, e.responseBody!!.completeness)
        assertEquals(size.toLong(), e.responseBody!!.storedBytes)
    }
}
