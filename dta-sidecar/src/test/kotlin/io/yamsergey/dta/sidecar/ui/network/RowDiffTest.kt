package io.yamsergey.dta.sidecar.ui.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A live socket's Messages page was built anew every 2 s: about 800 views, 9 to 61 ms of the main thread each time, and
 * the rows had no size until the next frame (D-400). Its rows are now appended and trimmed.
 */
class RowDiffTest {
    private fun run(was: List<String>, next: List<String>): Triple<List<String>, List<String>, List<String>> {
        val shown = was.toMutableList()
        val gone = ArrayList<String>()
        val made = ArrayList<String>()
        RowDiff.apply(shown, next, remove = { _, k -> gone += k }, add = { _, k -> made += k })
        return Triple(shown, gone, made)
    }

    @Test
    fun `new rows go to the end, trimmed ones leave the top and the rest are left alone`() {
        assertEquals(Triple(listOf("2", "3", "4", "5"), listOf("1"), listOf("4", "5")), run(listOf("1", "2", "3"), listOf("2", "3", "4", "5")))
        assertEquals(Triple(listOf("0", "1", "2"), emptyList(), listOf("0")), run(listOf("1", "2"), listOf("0", "1", "2")))
        assertEquals(Triple(listOf("1", "2"), emptyList(), emptyList()), run(listOf("1", "2"), listOf("1", "2")))
        assertEquals(listOf("7", "8"), run(listOf("1", "2"), listOf("7", "8")).first)
    }

    /** The Android views have no JVM harness: read from the sources. */
    @Test
    fun `a live read changes the messages' rows in place`() {
        val entry = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/EntryScreen.kt").readText()
        val draw = entry.substringAfter("private fun drawTab(").substringBefore("LinearLayout(context).apply")
        assertTrue("updateMessages(v)" in draw)
    }
}
