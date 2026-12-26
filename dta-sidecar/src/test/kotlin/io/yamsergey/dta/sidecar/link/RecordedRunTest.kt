package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.rpc.DtaJson
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The recorded run (feature 081): the sidekick's files read as they are, never written; the same order as `network_list`. */
class RecordedRunTest {
    @TempDir
    lateinit var dir: File

    private fun http(id: String, status: Int? = null) =
        HttpEntry(id, "r1-1", 1_000, "okhttp3", method = "GET", url = "http://h/$id", state = HttpState.COMPLETE, status = status)

    private fun line(e: NetworkEntry) = "{\"entry\":" + DtaJson.encodeToString(NetworkEntry.serializer(), e) + "}\n"

    private fun segment(index: Int, vararg entries: NetworkEntry): File {
        val segments = File(dir, "segments").also { it.mkdirs() }
        return File(segments, "seg-%06d.jsonl".format(index)).also { f -> f.writeText(entries.joinToString("") { line(it) }) }
    }

    @Test
    fun `no files is no recorded run`() {
        assertNull(RecordedRun.open(dir))
    }

    @Test
    fun `entries come newest first with the latest record of each id`() {
        segment(0, http("r1-1:1"), http("r1-1:2"), http("r1-1:3"))
        segment(1, http("r1-1:2", status = 200), http("r1-1:4"))
        val run = RecordedRun.open(dir)!!
        val page = run.list(limit = 100)
        assertEquals(listOf("r1-1:4", "r1-1:3", "r1-1:2", "r1-1:1"), page.entries.map { it.id })
        assertEquals(200, (page.entries[2] as HttpEntry).status, "the later record of an id wins")
        assertEquals(4, page.total)
        assertNull(page.next)
    }

    @Test
    fun `entries come in the order they were made when older ones were written again into later segments`() {
        // After eviction the journal rewrites what it keeps: older entries then stand behind newer ones.
        segment(3, http("r1000-1:13"), http("r2000-2:1"))
        segment(4, http("r1000-1:2"), http("r1000-1:14"))
        val run = RecordedRun.open(dir)!!
        assertEquals(listOf("r2000-2:1", "r1000-1:14", "r1000-1:13", "r1000-1:2"), run.list(limit = 10).entries.map { it.id })
    }

    @Test
    fun `what the device no longer holds is read from the state file`() {
        segment(0, http("r1-1:3"))
        File(dir, "state.json").writeText("""{"journalId":"j1","evicted":4,"archivedOnly":{"mac":5,"pc":2}}""")
        val run = RecordedRun.open(dir)!!
        assertEquals(4, run.evicted)
        assertEquals(mapOf("mac" to 5, "pc" to 2), run.archivedOnly)
    }

    @Test
    fun `pages continue after the last id and say how many are left`() {
        segment(0, *(1..5).map { http("r1-1:$it") }.toTypedArray())
        val run = RecordedRun.open(dir)!!
        val first = run.list(limit = 2)
        assertEquals(listOf("r1-1:5", "r1-1:4"), first.entries.map { it.id })
        assertEquals("r1-1:4", first.next)
        assertEquals(5, first.total)
        assertEquals(3, first.more, "N more is stated")
        val second = run.list(limit = 2, before = first.next)
        assertEquals(listOf("r1-1:3", "r1-1:2"), second.entries.map { it.id })
        val third = run.list(limit = 2, before = second.next)
        assertEquals(listOf("r1-1:1"), third.entries.map { it.id })
        assertNull(third.next)
        assertEquals(0, third.more)
    }

    @Test
    fun `entries below the eviction watermark are hidden`() {
        segment(0, http("r1-1:1"), http("r1-1:2"), http("r1-1:3"))
        File(dir, "state.json").writeText("""{"evictedThrough":{"r1-1":2},"journalId":"j1"}""")
        val run = RecordedRun.open(dir)!!
        assertEquals(listOf("r1-1:3"), run.list(limit = 10).entries.map { it.id })
        assertEquals("j1", run.journalId)
    }

    @Test
    fun `reading writes nothing`() {
        val f = segment(0, http("r1-1:1"))
        File(dir, "state.json").writeText("""{"journalId":"j1"}""")
        val before = dir.walkTopDown().filter { it.isFile }.associate { it.path to (it.lastModified() to it.length()) }
        val files = dir.walkTopDown().count()
        RecordedRun.open(dir)!!.run { list(10); scripts() }
        assertEquals(before, dir.walkTopDown().filter { it.isFile }.associate { it.path to (it.lastModified() to it.length()) })
        assertEquals(files, dir.walkTopDown().count(), "no file or folder is created")
        assertTrue(f.exists())
    }

    @Test
    fun `the scripts of the store are read in run order, rules among them`() {
        segment(0, http("r1-1:1"))
        val scripts = File(dir, "scripts").also { it.mkdirs() }
        File(scripts, "index.json").writeText("""{"order":["b2","a1"]}""")
        File(scripts, "a1.js").writeText("function onRequest(r) {}")
        File(scripts, "a1.json").writeText("""{"name":"mine","origin":"user","enabled":true,"installedAtMs":5}""")
        File(scripts, "b2.js").writeText("// dta-rule {}\nfunction onRequest(r) {}")
        File(scripts, "b2.json").writeText("""{"name":"Delay 1.5 s","origin":"rule","enabled":false,"installedAtMs":9}""")
        val list = RecordedRun.open(dir)!!.scripts()
        assertEquals(listOf("b2", "a1"), list.map { it.id })
        assertEquals(listOf(false, true), list.map { it.enabled })
        assertEquals(listOf("Delay 1.5 s", "mine"), list.map { it.name })
    }

    @Test
    fun `scripts are readable without any history`() {
        val scripts = File(dir, "scripts").also { it.mkdirs() }
        File(scripts, "index.json").writeText("""{"order":["a1"]}""")
        File(scripts, "a1.js").writeText("x")
        File(scripts, "a1.json").writeText("""{"name":"n"}""")
        assertTrue(RecordedRun.scriptsIn(dir).single().enabled, "enabled when the file does not say")
    }

    @Test
    fun `the first page of a thousand recorded requests is read inside the budget`() {
        segment(0, *(1..1000).map { http("r1-1:$it", status = 200) }.toTypedArray())
        val run = RecordedRun.open(dir)!!
        val started = System.nanoTime()
        val page = run.list(limit = 200)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertEquals(200, page.entries.size)
        assertTrue(ms < 1_000, "first page took $ms ms (budget 1000)")
        println("RecordedRun first page of 1000: $ms ms")
    }
}
