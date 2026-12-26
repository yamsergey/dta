package io.yamsergey.dta.sidecar.ui.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A row shows the path with its whole query (the query is never cut, US1) and the mark of a rule on a line of its own (FR-010, US3). */
class RowMarkTest {
    private val row = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/NetworkScreen.kt").readText().substringAfter("class RowView")

    @Test
    fun `the mark is not part of the path's text`() {
        val pathText = row.substringAfter("fun pathText")
        assertFalse("✎" in pathText, "a mark appended to the path is lost when the path is long")
        assertTrue("""mark.text = "✎ ${'$'}it"""" in row)
    }

    @Test
    fun `a request's path is not cut, a message's payload stays one line`() {
        assertTrue("""ui.label("", 16f, ui.text)""" in row, "the path is created without a line limit")
        assertTrue("path.maxLines = 1" in row.substringAfter("fun bindMessage"))
        assertTrue("path.maxLines = Int.MAX_VALUE" in row.substringAfter("fun bind(").substringBefore("fun bindMessage"))
    }
}
