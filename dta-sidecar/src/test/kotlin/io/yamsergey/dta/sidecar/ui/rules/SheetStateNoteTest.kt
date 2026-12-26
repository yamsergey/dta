package io.yamsergey.dta.sidecar.ui.rules

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** An open Add rule sheet hears the app's state. */
class SheetStateNoteTest {
    private val main = "src/main/kotlin/io/yamsergey/dta/sidecar/ui/"

    @Test
    fun `the screen tells the open sheet when the link changes`() {
        val status = File(main + "network/NetworkScreen.kt").readText().substringAfter("fun onStatus(status: LinkStatus) {").substringBefore("\n    }")
        assertTrue("sheet?.onStatus()" in status)
        assertTrue("rules.noteNow(" in File(main + "rules/AddRuleSheet.kt").readText())
    }
}
