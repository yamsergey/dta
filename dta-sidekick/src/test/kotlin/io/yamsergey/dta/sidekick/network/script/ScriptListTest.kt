package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.sidekick.util.IsoTime
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Spec 081 T006: the scripts of the app are a list (protocol 4): add, replace, order, enable, remove, clear by origin, chain, restart. */
class ScriptListTest {

    @TempDir
    lateinit var dir: File

    private var now = 5_000L
    private val runtime = ScriptRuntime(clock = { now++ })
    private val request = ScriptRequest("http://h/a", "GET", listOf(Header("A", "b")), "okhttp3", null, null)

    private fun chain(append: String) =
        """function onRequest(req) { var v = req.headers["X-Chain"]; req.headers["X-Chain"] = (v ? v : "") + "$append"; return req; }"""

    private fun run(): String? {
        val result = runtime.current()?.onRequest(request) ?: return null
        runtime.account(ScriptHandler.REQUEST, result, "e1")
        return ((result.effect as? Effect.Change)?.change as? RequestChange)?.headers?.firstOrNull { it.name == "X-Chain" }?.value
    }

    @Test
    fun `set without an id makes a new script with its own id, listed in the order they were set`() {
        val a = runtime.install(chain("a"), name = "a")
        val b = runtime.install(chain("b"), name = "b", origin = ScriptOrigin.RULE)
        assertNotEquals(a.id, b.id)
        val list = runtime.list()
        assertEquals(listOf(a.id, b.id), list.order)
        assertEquals(listOf("a", "b"), list.scripts.map { it.name })
        assertEquals(listOf(ScriptOrigin.USER, ScriptOrigin.RULE), list.scripts.map { it.origin })
        assertEquals(listOf(true, true), list.scripts.map { it.enabled })
    }

    @Test
    fun `set with an id replaces only that script, in its place, and resets only its counters`() {
        val a = runtime.install(chain("a"), name = "a").id
        val b = runtime.install(chain("b"), name = "b").id
        run(); run()
        assertEquals(2, runtime.info(a)!!.changes)
        assertEquals(2, runtime.info(b)!!.changes)
        val again = runtime.install(chain("A"), id = a, name = "a2")
        assertEquals(a, again.id)
        assertEquals(listOf(a, b), runtime.order(), "the replaced script keeps its place")
        assertEquals(0, runtime.info(a)!!.changes, "its counters start again")
        assertEquals("a2", runtime.info(a)!!.name)
        assertEquals(2, runtime.info(b)!!.changes, "the other's counters stay")
        assertEquals("Ab", run())
    }

    @Test
    fun `two scripts chain in list order, each sees the previous result, each has its own counters`() {
        val a = runtime.install(chain("a")).id
        val b = runtime.install(chain("b")).id
        assertEquals("ab", run())
        assertEquals(1, runtime.info(a)!!.invocations)
        assertEquals(1, runtime.info(a)!!.changes)
        assertEquals(1, runtime.info(b)!!.invocations)
        assertEquals(1, runtime.info(b)!!.changes)
        assertEquals(listOf(a, b), runtime.current()!!.ids)
    }

    @Test
    fun `a script that fails passes the traffic unchanged to the next one, and only it counts the error`() {
        val bad = runtime.install("function onRequest(req) { throw new Error('boom'); }").id
        val good = runtime.install(chain("g")).id
        assertEquals("g", run())
        assertEquals(1, runtime.info(bad)!!.errors)
        assertEquals(0, runtime.info(good)!!.errors)
    }

    @Test
    fun `a drop ends the chain, the later scripts do not run`() {
        val first = runtime.install("function onRequest(req) { return drop(); }").id
        val later = runtime.install(chain("x")).id
        val result = runtime.current()!!.onRequest(request)
        assertEquals(Effect.Drop, result.effect)
        assertEquals(listOf(first), result.parts.map { it.script.id })
        runtime.account(ScriptHandler.REQUEST, result, "e1")
        assertEquals(0, runtime.info(later)!!.invocations)
    }

    @Test
    fun `a disabled script stays listed and does not run, enabling it brings it back with its counters`() {
        val a = runtime.install(chain("a")).id
        val b = runtime.install(chain("b")).id
        run()
        assertEquals(false, runtime.setEnabled(a, false)!!.enabled)
        assertEquals("b", run())
        assertEquals(listOf(a, b), runtime.list().order, "still listed, in place")
        assertEquals(1, runtime.info(a)!!.changes, "counters kept")
        runtime.setEnabled(a, true)
        assertEquals("ab", run())
        assertNull(runtime.setEnabled("nope", true))
        runtime.setEnabled(a, false); runtime.setEnabled(b, false)
        assertNull(runtime.current(), "nothing enabled: the network path sees no script")
    }

    @Test
    fun `a script installed disabled is checked but idle`() {
        val a = runtime.install(chain("a"), enabled = false)
        assertEquals(false, a.enabled)
        assertEquals(listOf(ScriptHandler.REQUEST), a.handlers)
        assertNull(runtime.current())
        assertFailsWith<ScriptCompileException> { runtime.install("function (", enabled = false) }
    }

    @Test
    fun `a disabled script's timers do not run`() {
        val scheduler = io.yamsergey.dta.sidekick.util.ManualScheduler()
        val timed = ScriptRuntime(clock = { now }, timers = scheduler)
        val id = timed.install("""every(100, function () { log("tick"); });""").id
        scheduler.advance(100)
        assertEquals(1, timed.logs(0).lines.size)
        timed.setEnabled(id, false)
        scheduler.advance(500)
        assertEquals(1, timed.logs(0).lines.size)
        timed.setEnabled(id, true)
        scheduler.advance(100)
        assertEquals(2, timed.logs(0).lines.size)
    }

    @Test
    fun `remove takes one script, clear takes all or all of one origin`() {
        val u1 = runtime.install(chain("1"), origin = ScriptOrigin.USER).id
        val r1 = runtime.install(chain("2"), origin = ScriptOrigin.RULE).id
        val u2 = runtime.install(chain("3"), origin = ScriptOrigin.USER).id
        val r2 = runtime.install(chain("4"), origin = ScriptOrigin.RULE).id
        assertEquals(true, runtime.remove(r1))
        assertEquals(false, runtime.remove(r1))
        assertEquals(listOf(u1, u2, r2), runtime.order())
        assertEquals(1, runtime.clear(ScriptOrigin.RULE))
        assertEquals(listOf(u1, u2), runtime.order())
        assertEquals(2, runtime.clear())
        assertNull(runtime.current())
        assertEquals(0, runtime.clear())
    }

    @Test
    fun `restart restores every script with its order and enabled state`() {
        val store = ScriptStore(dir)
        val methods = NetworkScriptMethods(runtime, store) { null }
        fun set(name: String, source: String, origin: String = "user", enabled: Boolean = true) =
            methods.set(kotlinx.serialization.json.buildJsonObject {
                put("name", kotlinx.serialization.json.JsonPrimitive(name)); put("source", kotlinx.serialization.json.JsonPrimitive(source))
                put("origin", kotlinx.serialization.json.JsonPrimitive(origin)); put("enabled", kotlinx.serialization.json.JsonPrimitive(enabled))
            }).id
        val a = set("one", chain("a"))
        val b = set("two", chain("b"), origin = "rule", enabled = false)
        val c = set("three", chain("c"))
        methods.remove(kotlinx.serialization.json.buildJsonObject { put("id", kotlinx.serialization.json.JsonPrimitive(a)) })
        val a2 = set("one again", chain("A"))

        val restarted = ScriptRuntime(clock = { 9_000 })
        restarted.restore(ScriptStore(dir).load(), hooksUnavailable = null)
        assertEquals(listOf(b, c, a2), restarted.order())
        assertEquals(listOf(false, true, true), restarted.list().scripts.map { it.enabled })
        assertEquals(listOf(ScriptOrigin.RULE, ScriptOrigin.USER, ScriptOrigin.USER), restarted.list().scripts.map { it.origin })
        assertEquals(listOf(true, true, true), restarted.list().scripts.map { it.persisted })
        assertEquals(listOf(c, a2), restarted.current()!!.ids, "only the enabled ones run")
    }

    @Test
    fun `the start log has one line per enabled script with the contract's text`() {
        val a = runtime.install(chain("a"), name = "slow auth", origin = ScriptOrigin.USER, installedAtMs = 1_700_000_000_000).id
        val r = runtime.install(chain("b"), name = "Delay 1.5 s · /weather/places", origin = ScriptOrigin.RULE, installedAtMs = 1_700_000_100_000).id
        val off = runtime.install(chain("c"), name = "idle", enabled = false).id
        val lines = runtime.startLines()
        assertEquals(2, lines.size, "a disabled script has no line")
        assertEquals(
            "network script $a \"slow auth\" (user) active since ${IsoTime.format(1_700_000_000_000)}; it changes this app's network traffic; remove it with network_script_remove",
            lines[0],
        )
        assertEquals(
            "network script $r \"Delay 1.5 s · /weather/places\" (rule) active since ${IsoTime.format(1_700_000_100_000)}; it changes this app's network traffic; remove it with network_script_remove",
            lines[1],
        )
        assertTrue(lines.none { off in it })
    }

    @Test
    fun `a script that cannot apply is stated in the start log, not as active`() {
        runtime.restore(listOf(StoredScript("zz", "broken", ScriptOrigin.USER, true, "function (", 7)), hooksUnavailable = null)
        val line = runtime.startLines().single()
        assertTrue("network script zz \"broken\" (user) is installed but NOT applied" in line, line)
    }
}
