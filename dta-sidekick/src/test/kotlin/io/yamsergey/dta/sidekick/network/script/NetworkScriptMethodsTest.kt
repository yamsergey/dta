package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.protocol.network.ScriptEvents
import io.yamsergey.dta.protocol.network.ScriptLogLevel
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.ScriptsChanged
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NetworkScriptMethodsTest {

    @TempDir
    lateinit var dir: File

    private var unavailable: String? = null
    private val runtime = ScriptRuntime(clock = { 100 })
    private val events = mutableListOf<Pair<String, JsonElement?>>()
    private val methods by lazy { NetworkScriptMethods(runtime, ScriptStore(dir), publish = { n, d -> events += n to d }) { unavailable } }

    private fun params(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject
    private fun esc(s: String) = Json.encodeToString(kotlinx.serialization.serializer<String>(), s)
    private fun set(source: String, name: String = "s", extra: String = "") = methods.set(params("""{"source":${esc(source)},"name":${esc(name)}$extra}"""))

    @Test
    fun `a valid script becomes active, persisted and announced`() {
        val info = set("function onRequest(r) {}", name = "mine")
        assertEquals(true, info.enabled)
        assertEquals(true, info.persisted)
        val stored = ScriptStore(dir).load().single()
        assertEquals("function onRequest(r) {}", stored.source)
        assertEquals("mine", stored.name)
        assertEquals(100, stored.installedAtMs)
        assertEquals(ScriptEvents.CHANGED, events.single().first)
        val sent = DtaJson.decodeFromJsonElement(ScriptsChanged.serializer(), events.single().second!!)
        assertEquals(listOf(info.id), sent.scripts.map { it.id })
    }

    @Test
    fun `an invalid script is rejected with its location and the previous one stays`() {
        val first = set("function onRequest(r) {}").id
        events.clear()
        val e = assertFailsWith<InvalidParamsException> { set("function onRequest(r) {\n  return r.;\n}", extra = ""","id":"$first"""") }
        assertTrue("does not compile" in e.message!! && "line 2" in e.message!!, e.message)
        assertEquals("function onRequest(r) {}", methods.status(params("""{"id":"$first"}""")).source)
        assertEquals("function onRequest(r) {}", ScriptStore(dir).load().single().source)
        assertEquals(emptyList(), events, "nothing changed, nothing announced")
    }

    @Test
    fun `source and name are required, a script without handlers or too long is invalid`() {
        assertFailsWith<InvalidParamsException> { set("var x = 1;") }
        assertFailsWith<InvalidParamsException> { methods.set(null) }
        assertFailsWith<InvalidParamsException> { methods.set(params("""{"source":"function onRequest(r) {}"}""")) }
        assertFailsWith<InvalidParamsException> { set("x".repeat(NetworkScriptMethods.MAX_SOURCE_CHARS + 1)) }
        assertFailsWith<InvalidParamsException> { set("function onRequest(r) {}", extra = ""","origin":"robot"""") }
        assertFailsWith<InvalidParamsException> { set("function onRequest(r) {}", extra = ""","id":"../x"""") }
    }

    @Test
    fun `intervention unavailable is an error with the reason`() {
        unavailable = "requires API 28+ (device is API 26)"
        val e = assertFailsWith<IllegalStateException> { set("function onRequest(r) {}") }
        assertTrue("API 28" in e.message!!)
    }

    @Test
    fun `remove and clear forget the persisted scripts and announce`() {
        val a = set("function onRequest(r) {}").id
        val b = set("function onRequest(r) {}", extra = ""","origin":"rule"""").id
        events.clear()
        assertEquals(true, methods.remove(params("""{"id":"$a"}""")).removed)
        assertEquals(listOf(b), ScriptStore(dir).load().map { it.id })
        assertEquals(false, methods.remove(params("""{"id":"$a"}""")).removed)
        assertEquals(1, methods.clear(params("""{"origin":"rule"}""")).removed)
        assertEquals(emptyList(), ScriptStore(dir).load())
        assertEquals(0, methods.clear(null).removed)
        assertEquals(2, events.size, "the failed remove and the empty clear announce nothing")
    }

    @Test
    fun `status shows the source and logs page by position, one script's lines by id`() {
        val id = set("function onRequest(r) {}").id
        assertEquals("function onRequest(r) {}", methods.status(params("""{"id":"$id"}""")).source)
        assertFailsWith<InvalidParamsException> { methods.status(params("""{"id":"nope"}""")) }
        repeat(3) { runtime.log(ScriptLogLevel.LOG, null, null, "l$it", scriptId = if (it == 1) id else null) }
        assertEquals(listOf("l1", "l2"), methods.logs(params("""{"since":1}""")).lines.map { it.message })
        assertEquals(3, methods.logs(null).lines.size)
        assertEquals(listOf("l1"), methods.logs(params("""{"id":"$id"}""")).lines.map { it.message })
    }

    @Test
    fun `a script that cannot persist says so`() {
        val unusable = NetworkScriptMethods(runtime, ScriptStore(File(dir, "f").apply { writeText("x") })) { null }
        val info = unusable.set(params("""{"source":"function onRequest(r) {}","name":"n"}"""))
        assertEquals(false, info.persisted)
        assertEquals(listOf(DegradationCodes.NETWORK_SCRIPT_NOT_PERSISTED), runtime.degradations())
    }

    @Test
    fun `an enabled script names the libraries it cannot reach, in set, list and status`() {
        val note = "not applied to ktor-client (CIO engine) traffic"
        val named = NetworkScriptMethods(runtime, ScriptStore(dir), notReached = { listOf(note) }) { null }
        val id = named.set(params("""{"source":"function onRequest(r) {}","name":"n"}""")).id
        assertEquals(listOf(note), named.status(params("""{"id":"$id"}""")).notApplied)
        assertEquals(listOf(note), named.list().scripts.single().notApplied)
        named.enable(params("""{"id":"$id","on":false}"""))
        assertEquals(emptyList(), named.status(params("""{"id":"$id"}""")).notApplied, "a disabled script is not reached by anything")
    }

    @Test
    fun `origin is part of the listing`() {
        val id = set("function onRequest(r) {}", extra = ""","origin":"rule"""").id
        assertEquals(ScriptOrigin.RULE, methods.list().scripts.single { it.id == id }.origin)
    }
}
