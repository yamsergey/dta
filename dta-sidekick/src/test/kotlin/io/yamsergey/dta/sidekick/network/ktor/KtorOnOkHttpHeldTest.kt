package io.yamsergey.dta.sidekick.network.ktor

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.HttpRequest
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.sidekick.network.Initiators
import io.yamsergey.dta.sidekick.network.NetworkRecorder
import io.yamsergey.dta.sidekick.network.okhttp.CallContexts
import io.yamsergey.dta.sidekick.network.okhttp.DtaInterceptor
import io.yamsergey.dta.sidekick.network.okhttp.ScriptInterceptor
import io.yamsergey.dta.sidekick.network.script.ScriptRuntime
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Ktor on the OkHttp engine is scripted and recorded by the OkHttp stack underneath: a delay rule's hold is in the duration, and Ktor's capture adds nothing. */
class KtorOnOkHttpHeldTest {
    @TempDir lateinit var dir: File

    private val server = MockWebServer().apply { start() }
    private val store by lazy { NetworkStore(StorageDir(dir), pid = 7) }
    private val recorder by lazy { NetworkRecorder(store) { _, _ -> } }
    private val scripts = ScriptRuntime()
    private val contexts = CallContexts()
    private val client by lazy {
        val instrumented = OkHttpClient.Builder()
            .addInterceptor(ScriptInterceptor(recorder, contexts, Initiators(), scripts, null))
            .addNetworkInterceptor(DtaInterceptor(recorder, contexts, Initiators()))
            .build()
        HttpClient(OkHttp) { engine { preconfigured = instrumented } }
    }

    @AfterEach
    fun close() {
        client.close()
        server.shutdown()
        store.close()
    }

    /** The calls Ktor's hooks see: the original call's setResponse, then the saved call's. */
    private fun ktorHooks(response: HttpResponse) {
        val ktor = KtorRecorder(recorder) { null }
        val saved = response.call
        val original = saved.request.javaClass.getDeclaredField("\$\$delegate_0").apply { isAccessible = true }.get(saved.request) as HttpRequest
        ktor.onSetResponse(original.call, original.call.response)
        ktor.onSetResponse(saved, saved.response)
    }

    @Test
    fun `a delayed request has one entry, of the stack underneath, with the delay in its duration`() = runBlocking {
        server.enqueue(MockResponse().setBody("x"))
        scripts.install("""function onRequest(req) { sleep(600); }""")
        val response = client.get(server.url("/x").toString())
        assertEquals("x", response.bodyAsText())
        ktorHooks(response)
        val entry = store.currentRunSnapshot().filterIsInstance<HttpEntry>().single()
        assertEquals("okhttp3", entry.library)
        assertTrue((entry.durationMs ?: 0) >= 600, "the wait the app saw is in the duration: ${entry.durationMs} ms")
    }
}
