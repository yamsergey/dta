package io.yamsergey.dta.studio.network

import io.yamsergey.dta.protocol.network.HistoryScope
import kotlin.test.Test
import kotlin.test.assertTrue

class SearchStatementsTest {
    @Test
    fun `a search finished on the copy of a stopped app says the device was not read`() {
        val said = finalStatements(null, HistoryScope(false, 0, deviceNotRead = true, notRead = "the app is not running: this is the copy"))
        assertTrue(said.any { it.detail == "the app is not running: this is the copy" }, said.toString())
    }
}
