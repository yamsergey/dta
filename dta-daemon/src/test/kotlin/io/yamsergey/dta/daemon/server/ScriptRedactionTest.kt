package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptList
import io.yamsergey.dta.protocol.network.ScriptLogLevel
import io.yamsergey.dta.protocol.network.ScriptLogLine
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A secret is a secret in a script too: its source, its name and its log lines read by an agent are masked as network
 * entries are (072: the agents' setting, the same mask form); the plugin reads them as they are.
 */
class ScriptRedactionTest {
    private val secret = "SEED-QUERY-123"
    private val source = "// dta-rule {\"v\":1,\"target\":{\"kind\":\"exactUrl\",\"value\":\"http://h.test/echo?api_key=$secret\"}}\n" +
        "function onRequest(req){ if(req.url !== \"http://h.test/echo?api_key=$secret\") return; req.headers[\"Authorization\"] = \"Bearer $secret\"; req.headers[\"Cookie\"] = \"$secret\"; return req; }"

    private val fake = object : FakeOperations() {
        var set: String? = null
        override suspend fun networkScriptStatus(serial: String, pkg: String, id: String) = ScriptInfo(id, "Delay · /echo?api_key=$secret", source = source)
        override suspend fun networkScriptList(serial: String, pkg: String) = ScriptList(listOf(ScriptInfo("s1", "http://h.test/?token=$secret")), listOf("s1"))
        override suspend fun networkScriptLogs(serial: String, pkg: String, since: Long, id: String?) =
            io.yamsergey.dta.protocol.network.ScriptLogPage(listOf(ScriptLogLine(1, 0, ScriptLogLevel.LOG, message = "asked http://h.test/echo?api_key=$secret")), next = 2)
        override suspend fun networkScriptSet(serial: String, pkg: String, source: String, name: String, origin: io.yamsergey.dta.protocol.network.ScriptOrigin, id: String?) =
            ScriptInfo("s1", name, source = source).also { set = source }
    }
    private val agents = AgentSettings.inMemory(true)
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = agents)

    private fun call(method: String, kind: ClientKind, params: JsonObject = JsonObject(emptyMap())) = runBlocking { dispatcher.dispatch(method, params, kind) }.result.toString()

    private val id = buildJsonObject { put("id", "s1") }

    @Test
    fun `an agent reads no secret of a script, and the answer says it was masked`() {
        for (kind in listOf(ClientKind.CLI, ClientKind.MCP, ClientKind.MCP_HTTP)) {
            for ((op, params) in listOf("network.script.status" to id, "network.script.list" to JsonObject(emptyMap()), "network.script.logs" to JsonObject(emptyMap()))) {
                val answer = call(op, kind, params)
                assertFalse(secret in answer, "$kind $op: $answer")
                assertTrue("[redacted len=14 #" in answer, "$kind $op: $answer")
                assertTrue("\"forAgents\":true" in answer && "\"applied\":true" in answer, "$kind $op: $answer")
            }
        }
    }

    @Test
    fun `the plugin reads the script as it is, and agents do with the setting off`() {
        assertTrue(secret in call("network.script.status", ClientKind.IDE, id))
        agents.setRedaction(false)
        val answer = call("network.script.status", ClientKind.CLI, id)
        assertTrue(secret in answer && "\"applied\":false" in answer, answer)
    }

    @Test
    fun `a set script runs with the real value, and a masked source read back is refused`() {
        val answer = call("network.script.set", ClientKind.CLI, buildJsonObject { put("source", source); put("name", "x") })
        assertEquals(source, fake.set, "what the app runs")
        assertFalse(secret in answer, answer)
        val e = assertFailsWith<ClientException> {
            call("network.script.set", ClientKind.CLI, buildJsonObject { put("source", "var u = 'http://h.test/?api_key=[redacted len=14 #0123456789ab]';"); put("name", "x") })
        }
        assertTrue("masked" in e.message!!, e.message)
    }
}
