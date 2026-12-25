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

    // ---- All segments of one control share one label size

    @Test
    fun `the segments share the smallest size any of them needs`() {
        // Labels 4, 9 and 6 sp-widths long in 60 px rooms (the longest needs the smallest size).
        val widths = listOf<(Float) -> Float>({ it * 4f }, { it * 9f }, { it * 6f })
        val c = FitText.common(rooms = listOf(60f, 60f, 60f), checkWidths = listOf(0f, 0f, 0f), widthsAt = widths, maxSp = 14f, minSp = 10f)
        assertEquals(listOf(false, false, false).size, c.checks.size)
        assertTrue(widths[1](c.sp) <= 60f || c.sp == 10f, "${c.sp}")
        assertEquals(6.6f.coerceAtLeast(10f), c.sp, "9 widths in 60 px needs 6.7 sp: the floor is 10")
    }

    @Test
    fun `when all fit at the largest size they keep it`() {
        val c = FitText.common(listOf(200f, 200f), listOf(0f, 24f), listOf({ it * 4f }, { it * 4f }), 14f, 10f)
        assertEquals(14f, c.sp)
        assertEquals(listOf(false, true), c.checks, "a segment without a check has none; the one with it keeps it")
    }

    @Test
    fun `the selected segment keeps its check only when it fits at the common size`() {
        // Segment 0 selected (check 24 px, room 100 px, label 7 per sp): fits with the check at 10 sp (70 + 24); segment 1 forces 10 sp.
        val c = FitText.common(listOf(100f, 60f), listOf(24f, 0f), listOf({ it * 7f }, { it * 6f }), 14f, 10f)
        assertEquals(10f, c.sp)
        assertTrue(c.checks[0])
        // A tighter room for the selected one: no check, the size is still shared.
        val d = FitText.common(listOf(80f, 60f), listOf(24f, 0f), listOf({ it * 7f }, { it * 6f }), 14f, 10f)
        assertEquals(10f, d.sp)
        assertFalse(d.checks[0])
    }
}
