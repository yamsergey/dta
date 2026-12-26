package io.yamsergey.dta.studio.network

import io.yamsergey.dta.present.Statement
import io.yamsergey.dta.present.StatementKind
import kotlin.test.Test
import kotlin.test.assertEquals

/** Two scripts that acted on one entry are one "✎ scripted" mark in its header; its tooltip keeps both. */
class HeaderMarksTest {
    @Test
    fun `two script marks are one that says both`() {
        val first = Statement(StatementKind.SCRIPTED, detail = "script a changed body")
        val second = Statement(StatementKind.SCRIPTED, detail = "answered by the script b")
        val binary = Statement(StatementKind.BINARY)
        val marks = EntryDetailPane.headerMarks(listOf(first, second, binary))
        assertEquals(listOf(StatementKind.SCRIPTED, StatementKind.BINARY), marks.map { it.kind })
        assertEquals("Script a changed body.<br>Answered by the script b.", marks.first().sentence)
        assertEquals(listOf(first), EntryDetailPane.headerMarks(listOf(first)))
    }
}
