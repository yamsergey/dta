package io.yamsergey.dta.sidecar

import io.yamsergey.dta.sidecar.ui.Frame
import io.yamsergey.dta.sidecar.ui.Section
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SectionsTest {
    @Test
    fun `the bar is Network, Data, ViewModels, Layout`() {
        assertEquals(listOf("network", "data", "viewmodels", "layout"), Section.entries.map { it.screen })
    }

    @Test
    fun `shortcuts open the section their screen belongs to`() {
        assertEquals(Section.NETWORK, Section.of("network"))
        assertEquals(Section.DATA, Section.of("data"))
        assertEquals(Section.LAYOUT, Section.of("capture"))
        assertEquals(Section.NETWORK, Section.of("rules"))
        assertNull(Section.of("nope"))
        assertNull(Section.of(null))
    }

    @Test
    fun `two panes from 600 dp`() {
        assertFalse(Frame.twoPane(599))
        assertTrue(Frame.twoPane(600))
        assertTrue(Frame.twoPane(884))
    }
}
