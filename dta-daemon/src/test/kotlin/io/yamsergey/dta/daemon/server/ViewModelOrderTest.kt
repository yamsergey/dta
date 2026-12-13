package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/** 077 FR-010 (D-238): the ViewModel listing is in one order whatever order the app's stores gave it in, so the command line and MCP read the same. */
class ViewModelOrderTest {
    private val calls = AtomicInteger()
    private val fake = FakeOperations().also {
        it.sidekick = FakeSidekick { method, _ ->
            check(method == "runtime_viewmodels")
            val a = """{"id":"b1","className":"app.B","key":"k2","owner":"activity Main"}"""
            val b = """{"id":"a9","className":"app.A","key":"k1","owner":"activity Main"}"""
            val c = """{"id":"c3","className":"app.A","key":"k1","owner":"activity Other"}"""
            Json.parseToJsonElement(if (calls.getAndIncrement() % 2 == 0) """{"viewModels":[$a,$b,$c]}""" else """{"viewModels":[$c,$a,$b]}""")
        }
    }
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(false))

    private fun ids(kind: ClientKind) = runBlocking { dispatcher.dispatch("runtime.viewmodels", JsonObject(emptyMap()), kind).result.jsonObject["viewModels"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content } }

    @Test
    fun `two reads of the same ViewModels list them in the same order`() {
        val first = ids(ClientKind.MCP)
        val second = ids(ClientKind.CLI)
        assertEquals(first, second)
        assertEquals(listOf("a9", "b1", "c3"), first)
    }
}
