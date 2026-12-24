package io.yamsergey.dta.mcp

import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Spec 081 T007: the agent's tools for the script list: set (name, origin, id), list, status, enable, remove, clear, logs. */
class McpScriptToolsTest {

    private class Stdio(daemon: TestDaemon) : AutoCloseable {
        private val toServer = PipedOutputStream()
        private val fromServer = PipedInputStream(1 shl 20)
        private val serverOut = PipedOutputStream(fromServer)
        private val serverIn = PipedInputStream(toServer)
        private val server = thread { McpStdioServer.run(serverIn, serverOut, connect = { daemon.connect(ClientKind.MCP) }, logDir = Files.createTempDirectory("dta-mcp").toFile(), redirectStd = false) }
        private val reader = fromServer.bufferedReader()
        private var next = 2

        fun send(json: String) { toServer.write((json + "\n").toByteArray()); toServer.flush() }

        fun receive(id: Int): JsonObject {
            while (true) {
                val message = DtaJson.parseToJsonElement(reader.readLine() ?: error("server closed")).jsonObject
                if (message["id"]?.jsonPrimitive?.content == "$id") return message
            }
        }

        /** The tool's answer: its `result`, without the selection wrapper. */
        fun call(tool: String, arguments: String = "{}"): JsonObject {
            val id = next++
            send("""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}""")
            val result = receive(id)["result"]!!.jsonObject
            assertFalse(result["isError"]!!.jsonPrimitive.content.toBoolean(), result.toString())
            return DtaJson.decodeFromString(Selected.serializer(), result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content).result.jsonObject
        }

        init {
            send("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}""")
            receive(1)
            send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        }

        override fun close() { toServer.close(); server.join(5_000) }
    }

    @Test
    fun `the script tools are the list operations, and the old single-script words are gone`() {
        val tools = McpTools(call = { _, _ -> error("unused") })
        listOf("network_script_set", "network_script_list", "network_script_status", "network_script_enable", "network_script_remove", "network_script_clear", "network_script_logs").forEach {
            assertNotNull(tools.byTool(it), it)
        }
        val set = tools.byTool("network_script_set")!!
        assertTrue("close()" in set.description, "the script call for a WebSocket cut is taught: ${set.description}")
        assertEquals(listOf("source", "path", "name", "origin", "id"), set.params.map { it.name })
        assertTrue("network_script_list" in tools.byTool("network_script_status")!!.description)
    }

    @Test
    fun `an agent adds, lists, switches, replaces, removes and clears scripts`() {
        TestDaemon().use { daemon ->
            Stdio(daemon).use { s ->
                val a = s.call("network_script_set", """{"source":"function onRequest(r) {}","name":"tagger"}""")
                assertEquals("tagger", a["name"]!!.jsonPrimitive.content)
                assertEquals("user", a["origin"]!!.jsonPrimitive.content)
                val b = s.call("network_script_set", """{"source":"function onRequest(r) {}","name":"Delay","origin":"rule"}""")
                assertEquals("rule", b["origin"]!!.jsonPrimitive.content)

                val list = s.call("network_script_list")
                assertEquals(listOf(a["id"]!!.jsonPrimitive.content, b["id"]!!.jsonPrimitive.content), list["order"]!!.jsonArray.map { it.jsonPrimitive.content })
                assertEquals(listOf("tagger", "Delay"), list["scripts"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })

                val idB = b["id"]!!.jsonPrimitive.content
                assertEquals(false, s.call("network_script_enable", """{"id":"$idB","off":true}""")["enabled"]!!.jsonPrimitive.content.toBoolean())
                assertEquals(true, s.call("network_script_enable", """{"id":"$idB"}""")["enabled"]!!.jsonPrimitive.content.toBoolean())

                val again = s.call("network_script_set", """{"source":"function onRequest(r) { }","name":"Delay 2","origin":"rule","id":"$idB"}""")
                assertEquals(idB, again["id"]!!.jsonPrimitive.content)
                assertEquals(2, daemon.ops.scripts.size, "set with an id replaces")
                assertEquals("function onRequest(r) { }", s.call("network_script_status", """{"id":"$idB"}""")["source"]!!.jsonPrimitive.content)

                assertEquals(true, s.call("network_script_remove", """{"id":"${a["id"]!!.jsonPrimitive.content}"}""")["removed"]!!.jsonPrimitive.content.toBoolean())
                assertEquals(1, s.call("network_script_clear", """{"origin":"rule"}""")["removed"]!!.jsonPrimitive.content.toInt())
                assertEquals(emptyList<ScriptInfo>(), daemon.ops.scripts)
                assertEquals(ScriptOrigin.RULE, ScriptOrigin.valueOf("RULE"))
            }
        }
    }
}
