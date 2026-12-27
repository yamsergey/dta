package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

/** D-378: where a ViewModel's value holds a function goes to the clients that draw values (the plugin, the CLI), and to no other. */
class NonValueMarksTest {
    private val sidekick = FakeSidekick { method, _ ->
        val property = """{"path":"state","name":"state","kind":"stateflow","type":"State","value":{"onPick":"→ function"},"editable":false,"nonValues":[["onPick"]]}"""
        Json.parseToJsonElement(
            if (method == "runtime_viewmodels") """{"viewModels":[{"id":"v1","className":"app.Vm","properties":[$property]}]}"""
            else """{"part":"v1/state","name":"state","type":"State","kind":"stateflow","short":"State{}","value":{"onPick":"→ function"},"nonValues":[["onPick"]],"children":[$property]}""",
        )
    }
    private val fake = FakeOperations().also { it.sidekick = sidekick }

    private fun marks(op: String, kind: ClientKind?, redaction: Boolean): Int = runBlocking {
        val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(redaction))
        val params = buildJsonObject { if (op == "runtime.viewmodel") put("part", "v1/state") else put("form", "detailed") }
        val answer = dispatcher.dispatch(op, params, kind).result.toString()
        answer.split("\"nonValues\"").size - 1
    }

    @Test
    fun `the plugin and the CLI are told where the functions are, an agent's JSON is not`() {
        for (redaction in listOf(true, false)) {
            for (kind in listOf(ClientKind.IDE, ClientKind.CLI)) {
                assertEquals(1, marks("runtime.viewmodels", kind, redaction), "$kind $redaction")
                assertEquals(2, marks("runtime.viewmodel", kind, redaction), "$kind $redaction")
            }
            for (kind in listOf(ClientKind.MCP, ClientKind.MCP_HTTP, null)) {
                assertEquals(0, marks("runtime.viewmodels", kind, redaction), "$kind $redaction")
                assertEquals(0, marks("runtime.viewmodel", kind, redaction), "$kind $redaction")
            }
        }
    }
}
