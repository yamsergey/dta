package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.connection.AppConnection
import io.yamsergey.dta.protocol.network.ScriptEvents
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.ScriptsChanged
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.HelloResult
import io.yamsergey.dta.protocol.rpc.PROTOCOL_VERSION
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** Spec 081: the app's script list changes are forwarded while watched, also after the app starts again. */
@OptIn(ExperimentalCoroutinesApi::class)
class ScriptWatchTest {
    private class App : AppConnection {
        override val hello = HelloResult(PROTOCOL_VERSION, "dta-sidekick", "0.10.0", "io.example")
        override val events = MutableSharedFlow<Event>(extraBufferCapacity = 16)
        override var isOpen = true
        override suspend fun request(method: String, params: JsonObject?, timeout: Duration?): JsonElement = JsonNull
        override suspend fun close() { isOpen = false }
        fun push(list: ScriptsChanged) = events.tryEmit(Event(ScriptEvents.CHANGED, 1, DtaJson.encodeToJsonElement(ScriptsChanged.serializer(), list)))
    }

    private fun list(changes: Long) = ScriptsChanged(listOf(ScriptInfo("s1", "one", ScriptOrigin.USER, changes = changes)))

    @Test
    fun `forwards the pushed list over one connection after another`() = runTest {
        val first = App()
        val second = App()
        var dials = 0
        val seen = mutableListOf<ScriptsChanged>()
        val job = launch { ScriptWatch({ if (dials++ == 0) first else second }).watch().collect { seen += it } }
        runCurrent()
        first.push(list(1))
        first.events.tryEmit(Event("network.entry", 2, JsonNull))
        runCurrent()
        assertEquals(listOf(list(1)), seen)
        first.isOpen = false
        advanceTimeBy(2_000)
        runCurrent()
        second.push(list(2))
        runCurrent()
        assertEquals(listOf(list(1), list(2)), seen)
        job.cancel()
    }
}
