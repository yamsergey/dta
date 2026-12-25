package io.yamsergey.dta.sidecar.ui.kit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A segment's label never gets cut: it shrinks first, then gives up its check mark (found in the narrow detail pane: "Format...", "Gr..."). */
class FitTextTest {
    private fun width(sp: Float) = sp * 6f   // a label 6 sp-widths long

    @Test
    fun `a label that fits keeps its size and its check`() {
        val f = FitText.fit(available = 200f, checkWidth = 24f, widthAt = ::width, maxSp = 14f, minSp = 10f)
        assertEquals(14f, f.sp)
        assertTrue(f.showCheck)
    }

    @Test
    fun `a label that does not fit with the check shrinks until it does, never below the minimum`() {
        val f = FitText.fit(available = 100f, checkWidth = 24f, widthAt = ::width, maxSp = 14f, minSp = 10f)
        assertTrue(f.showCheck)
        assertTrue(width(f.sp) + 24f <= 100f, "${f.sp}")
        assertTrue(f.sp in 10f..14f)
    }

    @Test
    fun `when even the smallest label needs the room of the check, the check goes`() {
        val f = FitText.fit(available = 70f, checkWidth = 24f, widthAt = ::width, maxSp = 14f, minSp = 10f)
        assertFalse(f.showCheck)
        assertTrue(width(f.sp) <= 70f, "${f.sp}")
    }

    @Test
    fun `a label too wide at the minimum is at the minimum without the check, as small as it can be`() {
        val f = FitText.fit(available = 40f, checkWidth = 24f, widthAt = ::width, maxSp = 14f, minSp = 10f)
        assertEquals(10f, f.sp)
        assertFalse(f.showCheck)
    }
}
