package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.connection.AppConnection
import io.yamsergey.dta.daemon.connection.ConnectionLostException
import io.yamsergey.dta.daemon.connection.SidekickRpcException
import io.yamsergey.dta.daemon.discovery.ConnectionKey
import io.yamsergey.dta.protocol.rpc.ErrorCodes
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.HelloResult
import io.yamsergey.dta.protocol.rpc.PROTOCOL_VERSION
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/** Feature 081 FR-014: the daemon copies an app's saved filters onto its device while connected. */
class FilterSyncTest {
    private class App(pkg: String) : AppConnection {
        override val hello = HelloResult(PROTOCOL_VERSION, "dta-sidekick", "1", pkg)
        override val events: SharedFlow<Event> = MutableSharedFlow()
        override val isOpen = true
        val calls = mutableListOf<JsonObject?>()
        var failure: Exception? = null
        override suspend fun request(method: String, params: JsonObject?, timeout: Duration?): JsonElement {
            check(method == "network_filters_set") { method }
            failure?.let { throw it }
            calls += params
            return JsonPrimitive("ok")
        }
        override suspend fun close() {}
        fun words(i: Int) = calls[i]!!["words"]!!.jsonArray.map { it.jsonPrimitive.content }
    }

    private val a = ConnectionKey("emu", "app.a")
    private val a2 = ConnectionKey("phone", "app.a")
    private val b = ConnectionKey("emu", "app.b")
    private val apps = mutableMapOf<ConnectionKey, App?>(a to App("app.a"), a2 to App("app.a"), b to App("app.b"))
    private val saved = mutableMapOf("app.a" to listOf("-host:x.example.test", "-path:/health"), "app.b" to emptyList())
    private val lines = mutableListOf<String>()
    private var now = 7_000L
    private val sync = FilterSync(
        words = { saved[it].orEmpty() },
        openKeys = { apps.keys.toList() },
        held = { apps[it] },
        clock = { now },
        log = { lines += it },
    )

    @Test
    fun `a new connection gets the app's whole set and the time`() = runBlocking {
        sync.connected(a)
        val app = apps[a]!!
        assertEquals(listOf("-host:x.example.test", "-path:/health"), app.words(0))
        assertEquals("7000", app.calls[0]!!["syncedAtMs"]!!.jsonPrimitive.content)
        assertEquals(0, apps[b]!!.calls.size)
    }

    @Test
    fun `an app with no saved filters is told so, so a removed filter goes from the phone`() = runBlocking {
        sync.connected(b)
        assertEquals(emptyList(), apps[b]!!.words(0))
    }

    @Test
    fun `a change reaches every connection of that app and no other`() = runBlocking {
        saved["app.a"] = listOf("-path:/health")
        sync.changed("app.a")
        assertEquals(listOf("-path:/health"), apps[a]!!.words(0))
        assertEquals(listOf("-path:/health"), apps[a2]!!.words(0))
        assertEquals(0, apps[b]!!.calls.size)
    }

    @Test
    fun `an app that is not connected is skipped without a word`() = runBlocking {
        apps[a] = null
        sync.changed("app.a")
        assertEquals(1, apps[a2]!!.calls.size)
        assertEquals(emptyList(), lines)
    }

    @Test
    fun `an older sidekick without the method is noted once per connection`() = runBlocking {
        val old = apps[a]!!
        old.failure = SidekickRpcException(ErrorCodes.METHOD_NOT_FOUND, "Unknown method: network_filters_set")
        sync.connected(a)
        sync.changed("app.a")
        sync.changed("app.a")
        assertEquals(1, lines.size, lines.toString())
        assertTrue("app.a" in lines[0] && "older" in lines[0], lines[0])
        // The app restarted with a new sidekick: a new connection tries again.
        apps[a] = App("app.a")
        sync.connected(a)
        assertEquals(1, apps[a]!!.calls.size)
    }

    @Test
    fun `another failure is logged and the next change tries again`() = runBlocking {
        val app = apps[a]!!
        app.failure = ConnectionLostException("gone")
        sync.changed("app.a")
        assertEquals(1, lines.size)
        app.failure = null
        sync.changed("app.a")
        assertEquals(1, app.calls.size)
        assertEquals(1, lines.size)
    }
}
