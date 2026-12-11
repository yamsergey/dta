package io.yamsergey.dta.cli.format

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Feature 076 B1: `dta network storage` prints the statement and the numbers. */
class StorageFormatTest {
    private val f = Formatters(Style.PLAIN)

    @Test
    fun `the statement comes first, then where new history goes and what is on disk`() {
        val text = f.format("network.storage", Json.parseToJsonElement(
            """{"keepOnDisk":false,"active":"session","onDisk":{"exists":true,"bytes":2097152,"entries":18,"newestMs":1796920800000},"statement":"History is kept only while DTA runs. History on disk from earlier: 2.1 MB, readable in Archive."}""",
        ))
        val lines = text.lines()
        assertEquals("History is kept only while DTA runs. History on disk from earlier: 2.1 MB, readable in Archive.", lines[0])
        assertEquals("Keep on disk: off; new history goes to the session store.", lines[1])
        assertTrue(lines[2].startsWith("On disk: 2.0 MB, 18 entries, newest "), lines[2])
    }

    @Test
    fun `a move and a close are named`() {
        val on = f.format("network.storage.set", Json.parseToJsonElement(
            """{"keepOnDisk":true,"active":"disk","onDisk":{"exists":false},"statement":"s","moved":{"entries":5,"bodies":2,"ms":9}}""",
        ))
        assertTrue("Moved 5 entries and 2 bodies to disk in 9 ms." in on, on)
        val off = f.format("network.storage.set", Json.parseToJsonElement(
            """{"keepOnDisk":false,"active":"session","onDisk":{"exists":false},"statement":"s","closedEpochs":3}""",
        ))
        assertTrue("Closed 3 live epochs on disk" in off, off)
    }
}
