package io.yamsergey.dta.sidecar.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What Data and ViewModels have open: beside the list from 600 dp, over it on a phone (FR-072). */
class DetailStackTest {
    @Test
    fun `on a phone what is opened covers the section and back goes up a level`() {
        val s = DetailStack<String>(twoPane = false)
        assertFalse(s.coversSection)
        s.open("db", "tables")
        s.push("rows")
        assertEquals("rows", s.current)
        assertTrue(s.coversSection)
        assertTrue(s.back())
        assertEquals("tables", s.current)
        assertTrue(s.back())
        assertNull(s.current)
        assertFalse(s.coversSection)
        assertFalse(s.back(), "nothing left: Back leaves the sidecar")
    }

    @Test
    fun `beside the list the section keeps its bar and the opened row stays selected`() {
        val s = DetailStack<String>(twoPane = true)
        s.open("db", "tables")
        s.push("rows")
        assertFalse(s.coversSection)
        assertEquals("db", s.selected)
        assertEquals(2, s.depth)
    }

    @Test
    fun `opening another row replaces what was open, and back ends with nothing selected`() {
        val s = DetailStack<String>(twoPane = true)
        s.open("db", "tables")
        s.push("rows")
        s.open("prefs", "keys")
        assertEquals(1, s.depth)
        assertEquals("keys", s.current)
        assertEquals("prefs", s.selected)
        assertTrue(s.back())
        assertNull(s.selected)
    }

    @Test
    fun `the breakpoint is the one Network uses`() {
        assertFalse(DetailStack<String>(Frame.twoPane(599)).twoPane)
        assertTrue(DetailStack<String>(Frame.twoPane(600)).twoPane)
    }
}
