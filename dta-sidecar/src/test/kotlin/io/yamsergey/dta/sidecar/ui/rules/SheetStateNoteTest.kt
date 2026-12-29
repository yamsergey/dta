package io.yamsergey.dta.sidecar.ui.rules

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** An open Add rule sheet hears the app's state. */
class SheetStateNoteTest {
    private val main = "src/main/kotlin/io/yamsergey/dta/sidecar/ui/"

    private val sheet = File(main + "rules/AddRuleSheet.kt").readText()
    private fun body(signature: String) = sheet.substringAfter(signature).substringBefore("\n    }")

    @Test
    fun `the sheet shows the note on open and whenever the link changes, with no tap`() {
        val status = File(main + "network/NetworkScreen.kt").readText().substringAfter("fun onStatus(status: LinkStatus) {").substringBefore("\n    }")
        assertTrue("sheet?.onStatus()" in status)
        assertTrue("showAway()" in body("fun show() {"))
        assertTrue("showAway()" in body("fun onStatus() {"))
        assertTrue("rules.awayNote(session.link.status.state, session.link.status.silent)" in body("private fun showAway(): Boolean {"))
    }

    @Test
    fun `Turn on is off and refused while the app is away`() {
        assertTrue("isEnabled = note == null" in body("private fun showAway(): Boolean {"))
        assertTrue("if (showAway()) return" in body("private fun turnOn() {"))
    }
}
