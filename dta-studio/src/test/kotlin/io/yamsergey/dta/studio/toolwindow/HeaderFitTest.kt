package io.yamsergey.dta.studio.toolwindow

import junit.framework.TestCase

/** Feature 075 rule 7 (H1): the connection state is never cut; the combos and the captions give way first. */
class HeaderFitTest : TestCase() {
    private fun total(p: HeaderFit.Plan, connection: Int, captions: Int, gap: Int) =
        p.device + p.app + connection + (if (p.captions) captions else 0) + gap * (if (p.captions) 5 else 3)

    fun `test everything fits at 900 px`() {
        val p = HeaderFit.plan(available = 760, device = 250, app = 270, connection = 80, captions = 70, gap = 8)
        assertEquals(HeaderFit.Plan(true, 250, 270), p)
    }

    fun `test the captions go first, then the combos shrink, the connection stays whole`() {
        val p = HeaderFit.plan(available = 520, device = 250, app = 270, connection = 80, captions = 70, gap = 8)
        assertFalse(p.captions)
        assertTrue(total(p, 80, 70, 8) <= 520)
        assertTrue(p.device >= HeaderFit.MIN_COMBO && p.app >= HeaderFit.MIN_COMBO)
    }

    fun `test at 420 px the state still has its room`() {
        val p = HeaderFit.plan(available = 280, device = 250, app = 270, connection = 80, captions = 70, gap = 8)
        assertFalse(p.captions)
        assertTrue(total(p, 80, 70, 8) <= 280)
    }

    fun `test the shorter combo keeps its width, the longer one gives`() {
        val p = HeaderFit.plan(available = 400, device = 90, app = 270, connection = 80, captions = 70, gap = 8)
        assertEquals(90, p.device)
        assertTrue(p.app < 270)
    }

    fun `test below the minimum the state wins over the combos`() {
        val p = HeaderFit.plan(available = 120, device = 250, app = 270, connection = 80, captions = 70, gap = 8)
        assertEquals(HeaderFit.MIN_COMBO, p.device)
        assertEquals(HeaderFit.MIN_COMBO, p.app)
    }

    /** 079 P1: the app is what the person looks for: it gets what it needs, the Device combo gives the rest back. */
    fun `test the app combo keeps what it needs and the device combo shortens instead`() {
        val p = HeaderFit.plan(available = 520, device = 250, app = 270, connection = 80, captions = 70, gap = 8, appNeed = 190)
        assertEquals(190, p.app)
        assertEquals(520 - 80 - 24 - 190, p.device)
        assertFalse(p.captions)
    }

    fun `test with little room the device goes to its minimum before the app is cut below its need`() {
        val p = HeaderFit.plan(available = 300, device = 250, app = 270, connection = 60, captions = 70, gap = 8, appNeed = 190)
        assertEquals(HeaderFit.MIN_COMBO, p.device)
        assertEquals(300 - 60 - 24 - HeaderFit.MIN_COMBO, p.app)
    }

    fun `test a short device keeps its width and the app takes what is left`() {
        val p = HeaderFit.plan(available = 400, device = 90, app = 270, connection = 80, captions = 70, gap = 8, appNeed = 100)
        assertEquals(90, p.device)
        assertEquals(400 - 80 - 24 - 90, p.app)
    }
}
