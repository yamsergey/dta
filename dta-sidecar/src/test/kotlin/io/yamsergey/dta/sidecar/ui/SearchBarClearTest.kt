package io.yamsergey.dta.sidecar.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** The search bar is made around text that may already be there (a screen made again): its Clear button must say so. */
class SearchBarClearTest {
    @Test
    fun `clear starts visible when the field already holds text`() {
        val source = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/kit/Fab.kt").readText().substringAfter("fun Ui.searchBar(")
        assertTrue(Regex("""val clear = [^\n]*apply \{ visibility = clearShown\(edit\.text\) }""").containsMatchIn(source))
        assertTrue("clear.visibility = clearShown(s)" in source)
    }
}
