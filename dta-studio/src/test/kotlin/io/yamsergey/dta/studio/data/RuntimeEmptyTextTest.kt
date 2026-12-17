package io.yamsergey.dta.studio.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RuntimeEmptyTextTest {
    // D-278: at 420 px the chooser is a combo box above, so the empty state must not say "on the left".
    @Test
    fun `the empty state names no side`() {
        assertFalse("left" in RuntimeCaptions.choose)
        assertEquals("Select a section to see what the app holds.", RuntimeCaptions.choose)
    }
}
