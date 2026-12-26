package io.yamsergey.dta.sidecar.ui.kit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HyphenWrapTest {
    private val measure: (String) -> Int = { it.length * 10 }

    @Test
    fun `a long header name breaks after a hyphen, never inside a word`() {
        assertEquals("x-content-type-\noptions", HyphenWrap.wrap("x-content-type-options", 180, measure))
        assertEquals("strict-transport-\nsecurity", HyphenWrap.wrap("strict-transport-security", 180, measure))
    }

    @Test
    fun `a name that fits, or has no hyphen, is as it is`() {
        assertEquals("content-type", HyphenWrap.wrap("content-type", 180, measure))
        assertEquals("x".repeat(30), HyphenWrap.wrap("x".repeat(30), 180, measure))
    }

    @Test
    fun `the entry's name column uses it`() {
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/EntryScreen.kt").readText()
        assertTrue("HyphenWrap.wrap(" in screen.substringAfter("private fun rows(").substringBefore("private fun overview"))
    }
}
