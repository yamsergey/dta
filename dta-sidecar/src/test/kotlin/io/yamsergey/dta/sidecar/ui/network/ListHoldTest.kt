package io.yamsergey.dta.sidecar.ui.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A list under another screen is laid out taller; coming back puts it exactly where it was left (SIDECAR-121). */
class ListHoldTest {
    private val ids = (0 until 20).map { "r$it" }

    @Test
    fun `the row on top and its offset are put back, wherever the row is by then`() {
        val hold = ListHold()
        hold.hide(ids, first = 12, top = -40)
        // Covered twice (the Rules screen over an entry): the first place stays.
        hold.hide(ids, first = 3, top = 0)
        val back = hold.show(listOf("new1", "new2") + ids)!!
        assertEquals(14, back.index)
        assertEquals(-40, back.top)
        assertNull(hold.show(ids), "nothing is held any more")
    }

    @Test
    fun `the top bar is back before the list is laid out again`() {
        val main = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()
        val pushed = main.substringAfter("session.onPushed = ").substringBefore('\n')
        kotlin.test.assertTrue("bar.view.visibility" in pushed && "runOnMain" !in pushed, pushed)
    }

    @Test
    fun `a list left at its very top stays at the top, and a row that is gone moves nothing`() {
        val hold = ListHold()
        hold.hide(ids, first = 0, top = 0)
        assertNull(hold.show(ids))
        hold.hide(ids, first = 5, top = 0)
        assertNull(hold.show(ids.take(3)))
    }
}
