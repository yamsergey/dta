package io.yamsergey.dta.cli.format

import kotlin.test.Test
import kotlin.test.assertEquals

/** `network watch` prints an entry's line when it says something new: an entry written again without a visible change is not repeated. */
class ChangedLinesTest {
    @Test
    fun `one line per state of an entry`() {
        val lines = ChangedLines(keep = 2)
        val pending = "r1:1  05:32:16.560  <>  GET  h/a  .. pending"
        val done = "r1:1  05:32:16.560  <>  GET  h/a  200  8 ms"
        val other = "r1:2  05:32:18.576  <>  GET  h/a  .. pending"
        assertEquals(listOf(pending, other, done), listOf(pending, pending, other, pending, done, done).filter(lines::isNew))
    }

    @Test
    fun `only the last entries are remembered`() {
        val lines = ChangedLines(keep = 1)
        lines.isNew("r1:1  a")
        lines.isNew("r1:2  a")
        assertEquals(true, lines.isNew("r1:1  a"))
    }
}
