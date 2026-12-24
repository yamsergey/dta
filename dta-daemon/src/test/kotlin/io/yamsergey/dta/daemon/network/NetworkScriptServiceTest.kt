package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.connection.SidekickConnection
import io.yamsergey.dta.daemon.connection.SidekickRpcException
import io.yamsergey.dta.daemon.connection.TestWsServer
import io.yamsergey.dta.protocol.network.ScriptClearResult
import io.yamsergey.dta.protocol.network.ScriptLogLevel
import io.yamsergey.dta.protocol.network.ScriptLogLine
import io.yamsergey.dta.protocol.network.ScriptLogPage
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptList
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.ScriptRemoveResult
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import io.yamsergey.dta.protocol.rpc.MethodRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.long
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NetworkScriptServiceTest {

    private var lastParams: JsonObject? = null

    private fun registry() = MethodRegistry().apply {
        register("network_script_set") { ctx ->
            lastParams = ctx.params
            val source = ctx.params!!["source"]!!.jsonPrimitive.content
            if ("(" in source && ")" !in source) throw InvalidParamsException("script does not compile: missing ) at line 1, column 9")
            DtaJson.encodeToJsonElement(ScriptInfo.serializer(), ScriptInfo(id = ctx.params!!["id"]?.jsonPrimitive?.content ?: "abc", name = ctx.params!!["name"]!!.jsonPrimitive.content, installedAtMs = 1, persisted = true))
        }
        register("network_script_list") { DtaJson.encodeToJsonElement(ScriptList.serializer(), ScriptList(listOf(ScriptInfo("abc", "n"), ScriptInfo("def", "m", ScriptOrigin.RULE, enabled = false)), listOf("abc", "def"))) }
        register("network_script_status") { ctx -> lastParams = ctx.params; DtaJson.encodeToJsonElement(ScriptInfo.serializer(), ScriptInfo(id = ctx.params!!["id"]!!.jsonPrimitive.content, name = "n", source = "s")) }
        register("network_script_enable") { ctx -> lastParams = ctx.params; DtaJson.encodeToJsonElement(ScriptInfo.serializer(), ScriptInfo(id = "abc", name = "n", enabled = ctx.params!!["on"]!!.jsonPrimitive.boolean)) }
        register("network_script_remove") { ctx -> lastParams = ctx.params; DtaJson.encodeToJsonElement(ScriptRemoveResult.serializer(), ScriptRemoveResult(true)) }
        register("network_script_clear") { ctx -> lastParams = ctx.params; DtaJson.encodeToJsonElement(ScriptClearResult.serializer(), ScriptClearResult(3)) }
        register("network_script_logs") { ctx ->
            lastParams = ctx.params
            val since = ctx.params!!["since"]!!.jsonPrimitive.long
            DtaJson.encodeToJsonElement(ScriptLogPage.serializer(), ScriptLogPage(listOf(ScriptLogLine(since, 1, ScriptLogLevel.LOG, message = "m")), since + 1))
        }
    }

    private fun <T> withService(block: suspend (NetworkScriptService) -> T): T = runBlocking {
        TestWsServer(registry()).use { server ->
            val connection = SidekickConnection.connect(URI("ws://127.0.0.1:${server.port}/"))
            try {
                block(NetworkScriptService { connection })
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `set sends the source, name, origin and id and returns the script`() = withService { service ->
        assertEquals("abc", service.set("function onRequest(r) {}", "mine").id)
        assertEquals("function onRequest(r) {}", lastParams!!["source"]!!.jsonPrimitive.content)
        assertEquals("mine", lastParams!!["name"]!!.jsonPrimitive.content)
        assertEquals("user", lastParams!!["origin"]!!.jsonPrimitive.content)
        assertEquals("zz", service.set("function onRequest(r) {}", "mine", ScriptOrigin.RULE, id = "zz").id)
        assertEquals("rule", lastParams!!["origin"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a compile error comes back as the sidekick's message`() = withService { service ->
        val e = assertFailsWith<SidekickRpcException> { service.set("function (", "x") }
        assertTrue("line 1" in e.message!!, e.message)
    }

    @Test
    fun `list, status, enable, remove, clear and logs round-trip`() = withService { service ->
        assertEquals(listOf("abc", "def"), service.list().order)
        assertEquals(ScriptOrigin.RULE, service.list().scripts[1].origin)
        assertEquals("s", service.status("abc").source)
        assertEquals("abc", lastParams!!["id"]!!.jsonPrimitive.content)
        assertEquals(false, service.enable("abc", false).enabled)
        assertEquals(false, lastParams!!["on"]!!.jsonPrimitive.boolean)
        assertEquals(true, service.remove("abc"))
        assertEquals(3, service.clear(ScriptOrigin.RULE))
        assertEquals("rule", lastParams!!["origin"]!!.jsonPrimitive.content)
        assertEquals(3, service.clear())
        assertEquals(null, lastParams!!["origin"])
        assertEquals(8, service.logs(since = 7, id = "abc").next)
        assertEquals("abc", lastParams!!["id"]!!.jsonPrimitive.content)
    }
}
