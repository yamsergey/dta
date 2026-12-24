package io.yamsergey.dta.sidekick.network.okhttp

import io.yamsergey.dta.sidekick.network.Initiators
import io.yamsergey.dta.sidekick.network.NetworkRecorder
import io.yamsergey.dta.sidekick.network.script.ScriptRuntime
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/** A script's sleep() ends when the app's call is cancelled or times out: the client's own timer works on a held call. */
class ScriptSleepCancelTest {

    @TempDir
    lateinit var dir: File

    private val server = MockWebServer().apply { start() }
    private val store by lazy { NetworkStore(StorageDir(dir), pid = 7) }
    private val recorder by lazy { NetworkRecorder(store) { _, _ -> } }
    private val scripts = ScriptRuntime()
    private val client by lazy {
        OkHttpClient.Builder()
            .callTimeout(1, TimeUnit.SECONDS)
            .addInterceptor(ScriptInterceptor(recorder, CallContexts(), Initiators(), scripts, null))
            .addNetworkInterceptor(DtaInterceptor(recorder, CallContexts(), Initiators()))
            .build()
    }

    @AfterEach
    fun close() {
        server.shutdown()
        store.close()
    }

    @Test
    fun `a call held by sleep(60000) ends at the client's timeout, not a minute later`() {
        server.enqueue(MockResponse().setBody("x"))
        scripts.install("""function onRequest(req) { sleep(60000); description("held"); return drop(); }""")
        val started = System.nanoTime()
        try {
            client.newCall(Request.Builder().url(server.url("/held")).build()).execute().close()
            fail("the held call must fail")
        } catch (_: IOException) {
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms < 5_000, "the client's 1 s timeout ended the call: $ms ms")
    }
}
