package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptLogLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScriptRuntimeTest {

    private var now = 1_000L
    private val runtime = ScriptRuntime(clock = { now++ }, logCapacity = 5)
    private val request = ScriptRequest("http://h/a", "GET", listOf(Header("A", "b")), "okhttp3", "r1-1:1", null)

    @Test
    fun `nothing is active until a script is installed`() {
        assertNull(runtime.current())
        assertEquals(emptyList(), runtime.list().scripts)
    }

    @Test
    fun `install makes a script current, with id, time and handlers`() {
        val info = runtime.install("function onRequest(r) { return drop(); }", name = "drop all")
        val active = runtime.current()!!
        assertEquals(12, info.id.length)
        assertEquals(listOf(info.id), active.ids)
        assertEquals(listOf(ScriptHandler.REQUEST), info.handlers)
        assertEquals("drop all", info.name)
        assertEquals(true, info.enabled)
        assertTrue(info.installedAtMs >= 1_000)
    }

    @Test
    fun `the id is a random id, not a hash of the source`() {
        val a = runtime.install("function onRequest(r) {}").id
        val b = runtime.install("function onRequest(r) {}").id
        assertNotEquals(a, b)
        assertTrue(Regex("[0-9a-f]{12}").matches(a), a)
    }

    @Test
    fun `an invalid script keeps the previous one`() {
        val id = runtime.install("function onRequest(r) { return drop(); }").id
        val before = runtime.current()
        assertFailsWith<ScriptCompileException> { runtime.install("function (", id = id) }
        assertEquals(before, runtime.current())
        assertEquals(listOf(id), runtime.order())
    }

    @Test
    fun `a call in flight keeps the script it started with`() {
        val id = runtime.install("function onRequest(r) { return drop(); }").id
        val captured = runtime.current()!!
        runtime.install("function onRequest(r) {}", id = id)
        assertEquals(Effect.Drop, captured.onRequest(request).effect)
        assertEquals(Effect.None, runtime.current()!!.onRequest(request).effect)
    }

    @Test
    fun `clear deactivates`() {
        runtime.install("function onRequest(r) {}")
        assertEquals(1, runtime.clear())
        assertNull(runtime.current())
        assertEquals(0, runtime.clear())
    }

    private fun parts(id: String, vararg results: ScriptResult<*>) =
        ScriptResult<Any>(Effect.None, parts = results.map { ScriptPart(ScriptRef(id, "n", io.yamsergey.dta.protocol.network.ScriptOrigin.USER), ScriptHandler.REQUEST, it) })

    @Test
    fun `accounting counts invocations, changes and errors and logs errors with the entry`() {
        val id = runtime.install("function onRequest(r) {}").id
        runtime.account(ScriptHandler.REQUEST, parts(id, ScriptResult<Any>(Effect.None)), "r1-1:1")
        runtime.account(ScriptHandler.REQUEST, parts(id, ScriptResult<Any>(Effect.Drop)), "r1-1:2")
        runtime.account(ScriptHandler.REQUEST, parts(id, ScriptResult<Any>(Effect.None, delayMs = 5)), "r1-1:3")
        runtime.account(ScriptHandler.REQUEST, parts(id, ScriptResult<Any>(Effect.None, error = "onRequest: boom")), "r1-1:4")
        val info = runtime.info(id)!!
        assertEquals(4, info.invocations)
        assertEquals(2, info.changes, "a drop and a delay are changes")
        assertEquals(1, info.errors)
        val error = runtime.logs(0).lines.single { it.level == ScriptLogLevel.ERROR }
        assertEquals("r1-1:4", error.entryId)
        assertEquals(id, error.scriptId)
        assertEquals(ScriptHandler.REQUEST, error.handler)
        assertTrue("boom" in error.message)
    }

    @Test
    fun `a description of a call that changed nothing goes to the log with the entry, not lost`() {
        val id = runtime.install("function onRequest(r) {}").id
        runtime.account(ScriptHandler.REQUEST, parts(id, ScriptResult<Any>(Effect.None, description = "looked at auth")), "r1-1:7")
        val line = runtime.logs(0).lines.single()
        assertEquals("r1-1:7", line.entryId)
        assertEquals("looked at auth (nothing changed)", line.message)
        assertEquals(0, runtime.info(id)!!.changes)
    }

    @Test
    fun `script log lines reach the runtime log`() {
        val id = runtime.install("function onRequest(r) { log('hello', r.url); }").id
        runtime.current()!!.onRequest(request)
        val line = runtime.logs(0).lines.single()
        assertEquals("hello http://h/a", line.message)
        assertEquals(id, line.scriptId)
    }

    @Test
    fun `logs page from a position and state what the ring lost`() {
        repeat(8) { runtime.log(ScriptLogLevel.LOG, null, null, "line $it") }
        val all = runtime.logs(0)
        assertEquals(listOf("line 3", "line 4", "line 5", "line 6", "line 7"), all.lines.map { it.message })
        assertEquals(3, all.skipped)
        assertEquals(8, all.next)
        val newer = runtime.logs(6)
        assertEquals(listOf("line 6", "line 7"), newer.lines.map { it.message })
        assertEquals(0, newer.skipped)
        assertEquals(emptyList(), runtime.logs(8).lines)
    }

    @Test
    fun `status shows the source`() {
        val id = runtime.install("function onRequest(r) {}").id
        assertEquals("function onRequest(r) {}", runtime.info(id)!!.source)
        assertNull(runtime.list().scripts.single().source, "the list leaves sources out")
    }

    private fun stored(source: String, id: String = "abc", time: Long = 7, enabled: Boolean = true) =
        StoredScript(id, "n", io.yamsergey.dta.protocol.network.ScriptOrigin.USER, enabled, source, time)

    @Test
    fun `restoring a persisted script activates it with its original install time`() {
        runtime.restore(listOf(stored("function onRequest(r) {}")), hooksUnavailable = null)
        val info = runtime.info("abc")!!
        assertEquals(7, info.installedAtMs)
        assertEquals(true, info.persisted)
        assertEquals(listOf("abc"), runtime.current()!!.ids)
        assertEquals(emptyList(), runtime.summary()!!.unavailable)
    }

    @Test
    fun `a persisted script that no longer compiles is reported, not dropped silently`() {
        runtime.restore(listOf(stored("function (")), hooksUnavailable = null)
        assertNull(runtime.current())
        val summary = runtime.summary()!!
        assertTrue("no longer compiles" in summary.unavailable.single(), summary.unavailable.toString())
        assertTrue("abc" in summary.unavailable.single())
        assertEquals(listOf(io.yamsergey.dta.protocol.layout.DegradationCodes.NETWORK_SCRIPT_UNAVAILABLE), runtime.degradations())
    }

    @Test
    fun `a persisted script cannot apply without hooks, and says why`() {
        runtime.restore(listOf(stored("function onRequest(r) {}")), hooksUnavailable = "requires API 28+")
        assertTrue("API 28" in runtime.summary()!!.unavailable.single())
        assertTrue("API 28" in runtime.info("abc")!!.unavailable!!)
    }

    /** Feature 020: a script's timers live as long as it is the installed one. */
    @Test
    fun `timers stop when the script is replaced or cleared, and their errors are counted and logged`() {
        val scheduler = io.yamsergey.dta.sidekick.util.ManualScheduler()
        val timed = ScriptRuntime(clock = { now }, timers = scheduler)
        val id = timed.install("""every(100, function () { log("a"); });""").id
        scheduler.advance(250)
        assertEquals(listOf("a", "a"), timed.logs(0).lines.map { it.message })
        timed.install("""every(100, function () { throw new Error("b"); });""", id = id)
        scheduler.advance(100)
        assertEquals(listOf("a", "a", "timer: Error: b (line 1)"), timed.logs(0).lines.map { it.message }, "the first script's timer stopped")
        assertEquals(ScriptHandler.TIMER, timed.logs(0).lines.last().handler)
        assertEquals(1, timed.info(id)!!.errors)
        timed.clear()
        scheduler.advance(1000)
        assertEquals(3, timed.logs(0).lines.size)
        assertEquals(0, scheduler.pending)
    }
}
