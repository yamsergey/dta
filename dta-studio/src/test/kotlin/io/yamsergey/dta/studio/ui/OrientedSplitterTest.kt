package io.yamsergey.dta.studio.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Feature 079 (V2): the Network split has a proportion for each orientation: 0.68 side by side, 0.44 stacked, each kept on its own. */
class OrientedSplitterTest : BasePlatformTestCase() {
    private val key = "dta.test.oriented.split"

    override fun setUp() {
        super.setUp()
        listOf(key, "$key.vertical").forEach { PropertiesComponent.getInstance().unsetValue(it) }
    }

    fun `test each orientation has its own default`() {
        val s = OrientedSplitter(key, 0.68f, 0.44f)
        assertFalse(s.isVertical)
        assertEquals(0.68f, s.proportion, 0.001f)
        s.vertical = true
        assertTrue(s.orientation)
        assertEquals(0.44f, s.proportion, 0.001f)
        s.vertical = false
        assertEquals(0.68f, s.proportion, 0.001f)
    }

    fun `test a proportion the person sets is kept for its orientation only, also in a new splitter`() {
        val s = OrientedSplitter(key, 0.68f, 0.44f)
        s.vertical = true
        s.proportion = 0.3f
        s.vertical = false
        assertEquals(0.68f, s.proportion, 0.001f)
        s.proportion = 0.8f
        s.vertical = true
        assertEquals(0.3f, s.proportion, 0.001f)
        val again = OrientedSplitter(key, 0.68f, 0.44f)
        assertEquals(0.8f, again.proportion, 0.001f)
        again.vertical = true
        assertEquals(0.3f, again.proportion, 0.001f)
    }
}
