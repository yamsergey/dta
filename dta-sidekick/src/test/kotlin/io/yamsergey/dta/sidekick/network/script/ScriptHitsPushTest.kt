package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.ScriptEvents
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptsChanged
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.sidekick.util.TaskScheduler
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A script's hit count is pushed (`network.script.changed`) when it changes, at most once per 500 ms (feature 081, rules). */
class ScriptHitsPushTest {

    /** Time and scheduled tasks by hand. */
    private class ManualScheduler : TaskScheduler {
        var now = 10_000L
        private val tasks = ArrayList<Pair<Long, () -> Unit>>()
        override fun nowMs() = now
        override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
            val entry = (now + delayMs) to task
            tasks += entry
            return { tasks.remove(entry) }
        }
        fun advance(ms: Long) {
            val to = now + ms
            while (true) {
                val next = tasks.filter { it.first <= to }.minByOrNull { it.first } ?: break
                tasks.remove(next)
                now = maxOf(now, next.first)
                next.second()
            }
            now = to
        }
    }

    @TempDir
    lateinit var dir: File

    private val scheduler = ManualScheduler()
    private val runtime = ScriptRuntime(clock = { 100 })
    private val events = mutableListOf<Pair<String, JsonElement?>>()
    private val methods by lazy {
        NetworkScriptMethods(runtime, ScriptStore(dir), publish = { n, d -> events += n to d }, scheduler = scheduler) { null }.also { it.install(io.yamsergey.dta.protocol.rpc.MethodRegistry()) }
    }

    private fun request() = ScriptRequest("http://h/x", "GET", listOf(Header("Accept", "*/*")), "okhttp3", "r1", null)

    private fun installDelaying(): String {
        val id = runtime.install("""function onRequest(req){ sleep(1); description("held"); }""", name = "slow rule").id
        methods // the methods hook the runtime's counters
        events.clear()
        return id
    }

    private fun hit() {
        val chain = runtime.current()!!
        runtime.account(ScriptHandler.REQUEST, chain.onRequest(request()), "e1")
    }

    private fun counts() = events.filter { it.first == ScriptEvents.CHANGED }.map {
        DtaJson.decodeFromJsonElement(ScriptsChanged.serializer(), it.second!!).scripts.single().changes
    }

    @Test
    fun `a hit is pushed with the new count`() {
        installDelaying()
        hit()
        scheduler.advance(0)
        assertEquals(listOf(1L), counts())
    }

    @Test
    fun `many hits in a moment are pushed at most once per 500 ms and the last push has the last count`() {
        installDelaying()
        repeat(10) { hit(); scheduler.advance(20) }
        scheduler.advance(600)
        val c = counts()
        assertTrue(c.size <= 2, "pushes: $c")
        assertEquals(10L, c.last())
    }

    @Test
    fun `hits further apart than 500 ms are each pushed`() {
        installDelaying()
        repeat(3) { hit(); scheduler.advance(700) }
        assertEquals(listOf(1L, 2L, 3L), counts())
    }

    @Test
    fun `a call that changed nothing pushes nothing`() {
        runtime.install("""function onRequest(req){ }""", name = "quiet")
        methods
        events.clear()
        val chain = runtime.current()!!
        runtime.account(ScriptHandler.REQUEST, chain.onRequest(request()), "e1")
        scheduler.advance(1_000)
        assertTrue(events.isEmpty(), "pushes: ${events.size}")
    }
}
