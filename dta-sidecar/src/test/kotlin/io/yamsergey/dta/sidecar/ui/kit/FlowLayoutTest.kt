package io.yamsergey.dta.sidecar.ui.kit

import kotlin.test.Test
import kotlin.test.assertEquals

/** Chips that wrap onto the next line, as in the approved mockup (a plain function: no views). */
class FlowLayoutTest {
    @Test
    fun `chips that fit stay on one line with the gap between them`() {
        val p = FlowLayout.arrange(listOf(100 to 32, 80 to 32), maxWidth = 300, hGap = 8, vGap = 8)
        assertEquals(listOf(0 to 0, 108 to 0), p.positions)
        assertEquals(188 to 32, p.size)
    }

    @Test
    fun `a chip that does not fit starts the next line`() {
        val p = FlowLayout.arrange(listOf(150 to 32, 150 to 32, 100 to 32), maxWidth = 320, hGap = 8, vGap = 8)
        assertEquals(listOf(0 to 0, 158 to 0, 0 to 40), p.positions)
        assertEquals(308 to 72, p.size)
    }

    @Test
    fun `a chip wider than the line sits alone and is cut to the line`() {
        val p = FlowLayout.arrange(listOf(50 to 32, 500 to 32), maxWidth = 300, hGap = 8, vGap = 8)
        assertEquals(listOf(0 to 0, 0 to 40), p.positions)
        assertEquals(listOf(50, 300), p.widths)
    }

    @Test
    fun `nothing makes nothing`() {
        assertEquals(0 to 0, FlowLayout.arrange(emptyList(), 300, 8, 8).size)
    }
}
