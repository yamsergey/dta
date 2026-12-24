package io.yamsergey.dta.sidekick.network.store

import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.rpc.DtaJson
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Feature 081 (A7): the reader reads the journal's files, the same pages as the store, and writes nothing. */
class JournalReaderTest {
    @TempDir
    lateinit var dir: File

    private fun http(id: String) = HttpEntry(id, "r1-1", 1_000, "okhttp3", method = "GET", url = "http://h/$id", state = HttpState.COMPLETE)

    private fun line(id: String) = DtaJson.encodeToString(EntryRecord.serializer(), EntryRecord(http(id))) + "\n"

    private fun segment(index: Int, vararg ids: String): File {
        val dirs = File(dir, "segments").also { it.mkdirs() }
        return File(dirs, "seg-%06d.jsonl".format(index)).also { f -> f.writeText(ids.joinToString("") { line(it) }) }
    }

    private fun reader(evicted: (String) -> Boolean = { false }) = JournalReader(File(dir, "segments"), evicted)

    @Test
    fun `pages equal the store's journal pages for the same files`() {
        val s = NetworkStore(StorageDir(dir), pid = 1, bounds = StoreBounds(segmentBytes = 600))
        assertTrue(s.awaitLoaded())
        repeat(12) { s.upsert(HttpEntry(s.nextId(), s.runId, 1_000L + it, "okhttp3", method = "GET", url = "http://h/$it", state = HttpState.COMPLETE)) }
        s.flush()
        val r = JournalReader.open(dir)!!.reader
        var cursor: String? = null
        var viaStore: String? = null
        val a = ArrayList<String>()
        val b = ArrayList<String>()
        for (round in 0 until 20) {
            val mine = r.page(cursor, 5)
            val theirs = s.journal(viaStore, 5)
            assertEquals(theirs.records.map { it.id }, mine.records.map { it.id })
            assertEquals(theirs.next, mine.next)
            assertEquals(theirs.end, mine.end)
            a += mine.records.map { it.id }
            b += theirs.records.map { it.id }
            cursor = mine.next
            viaStore = theirs.next
            if (mine.end) break
        }
        assertEquals(12, a.size)
        assertEquals(b, a)
        assertTrue(r.segmentFiles().size > 1, "more than one segment")
        s.close()
    }

    @Test
    fun `a last line the writer has not finished is skipped and read on the next page`() {
        val f = segment(0, "r1-1:1", "r1-1:2")
        f.appendText(line("r1-1:3").dropLast(10)) // cut in the middle, no newline
        val first = reader().page(null, 100)
        assertEquals(listOf("r1-1:1", "r1-1:2"), first.records.map { it.id })
        assertEquals("0:2", first.next)
        f.writeText(line("r1-1:1") + line("r1-1:2") + line("r1-1:3"))
        val second = reader().page(first.next, 100)
        assertEquals(listOf("r1-1:3"), second.records.map { it.id })
        assertEquals("0:3", second.next)
    }

    @Test
    fun `a bad line in the middle is skipped and counted`() {
        val f = segment(0, "r1-1:1")
        f.appendText("not json\n" + line("r1-1:2"))
        val page = reader().page(null, 100)
        assertEquals(listOf("r1-1:1", "r1-1:2"), page.records.map { it.id })
        assertEquals("0:3", page.next)
    }

    @Test
    fun `a segment that is gone while it is read is stated, not thrown`() {
        segment(0, "r1-1:1")
        // listed, then not readable: a link to a file that eviction deleted
        val gone = File(File(dir, "segments"), "seg-000001.jsonl")
        Files.createSymbolicLink(gone.toPath(), File(dir, "nowhere").toPath())
        segment(2, "r1-1:2")
        val page = reader().page(null, 100)
        assertEquals(listOf("r1-1:1", "r1-1:2"), page.records.map { it.id })
        assertEquals(listOf(1), page.lost)
        assertTrue(page.end)
    }

    @Test
    fun `the eviction watermark is honoured`() {
        segment(0, "r1-1:1", "r1-1:2", "r1-1:3")
        File(dir, "state.json").writeText(DtaJson.encodeToString(StoreState.serializer(), StoreState(evictedThrough = mapOf("r1-1" to 2L), journalId = "j1")))
        val opened = assertNotNull(JournalReader.open(dir))
        assertEquals("j1", opened.journalId)
        val page = opened.reader.page(null, 100)
        assertEquals(listOf("r1-1:3"), page.records.map { it.id })
        assertEquals("0:3", page.next, "evicted lines are still lines of the cursor")
    }

    @Test
    fun `reading never writes`() {
        segment(0, "r1-1:1", "r1-1:2")
        segment(1, "r1-1:3")
        File(dir, "state.json").writeText(DtaJson.encodeToString(StoreState.serializer(), StoreState(journalId = "j1")))
        fun snapshot() = dir.walkTopDown().associate { it.relativeTo(dir).path to (it.lastModified() to if (it.isFile) it.length() else -1L) }
        val before = snapshot()
        Thread.sleep(20)
        val opened = JournalReader.open(dir)!!
        opened.reader.page(null, 1)
        opened.reader.page("0:1", 100)
        opened.reader.linesAfter("0:0")
        assertEquals(before, snapshot())
    }

    @Test
    fun `no history, no reader`() {
        assertEquals(null, JournalReader.open(dir))
    }
}
