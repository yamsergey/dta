package io.yamsergey.dta.studio.toolwindow

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
    fun `an export from the copy of a stopped app says the device was not read`() {
        val o = buildJsonObject {
            put("entries", 3); put("webSocketMessages", 0); put("bodies", 2)
            put("scope", buildJsonObject { put("notRead", "the app is not running: this is the copy") })
        }
        val said = exportStatement(o, false, "/tmp/a.har")
        assertTrue("the app is not running: this is the copy" in said, said)
    }

    /** DELTA13 (SIDECAR-154): with nothing held of a stopped app the daemon answers `deviceNotRead` with no account of a copy. */
    @Test
    fun `an export with nothing held of a stopped app says the device was not read, in the words the CLI uses`() {
        val o = buildJsonObject {
            put("entries", 0); put("webSocketMessages", 0); put("bodies", 0)
            put("scope", buildJsonObject { put("deviceNotRead", true) })
        }
        assertEquals("Exported (secrets masked) 0 entries, 0 WebSocket messages, 0 bodies. In the file: the app is not running: the history it recorded on the device " +
            "was not read. Start the app and ask again, or read it with DTA on the device. Saved to /tmp/a.har.", exportStatement(o, false, "/tmp/a.har"))
    }

    @Test
    fun `records that could not be read from the device are said`() {
        val o = buildJsonObject { put("entries", 3); put("webSocketMessages", 0); put("bodies", 2); put("recordsNotRead", 2900) }
        assertEquals("Exported (secrets masked) 3 entries, 0 WebSocket messages, 2 bodies. 2900 records on the device were not read and are not in the file. Saved to /tmp/a.har.",
            exportStatement(o, false, "/tmp/a.har"))
    }

    /** D-442: one of anything is said in the singular. */
    @Test
    fun `the statement says one of each in the singular`() {
        val o = buildJsonObject { put("entries", 1); put("webSocketMessages", 1); put("bodies", 1); put("recordsNotRead", 1) }
        assertEquals("Exported (secrets masked) 1 entry, 1 WebSocket message, 1 body. 1 record on the device was not read and is not in the file. Saved to /tmp/a.har.",
            exportStatement(o, false, "/tmp/a.har"))
    }
}
