package io.yamsergey.dta.studio.toolwindow

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class ExportStatementTest {
    private fun answer(omitted: Int) = buildJsonObject { put("entries", 3); put("webSocketMessages", 0); put("bodies", 2); put("bodiesOmitted", omitted) }

    @Test
    fun `the statement says what was masked and counts what was left out, one body as one`() {
        assertEquals("Exported (secrets masked) 3 entries, 0 WebSocket messages, 2 bodies. 1 body left out (the file says why). Saved to /tmp/a.har.",
            exportStatement(answer(1), false, "/tmp/a.har"))
        assertEquals("Exported with secrets 3 entries, 0 WebSocket messages, 2 bodies. 2 bodies left out (the file says why). Saved to /tmp/a.har.",
            exportStatement(answer(2), true, "/tmp/a.har"))
        assertEquals("Exported with secrets 3 entries, 0 WebSocket messages, 2 bodies to /tmp/a.har.", exportStatement(answer(0), true, "/tmp/a.har"))
    }

    @Test
    fun `records that could not be read from the device are said`() {
        val o = buildJsonObject { put("entries", 3); put("webSocketMessages", 0); put("bodies", 2); put("recordsNotRead", 2900) }
        assertEquals("Exported (secrets masked) 3 entries, 0 WebSocket messages, 2 bodies. 2900 records on the device were not read and are not in the file. Saved to /tmp/a.har.",
            exportStatement(o, false, "/tmp/a.har"))
    }
}
