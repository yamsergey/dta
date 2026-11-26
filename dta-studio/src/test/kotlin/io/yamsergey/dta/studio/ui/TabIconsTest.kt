package io.yamsergey.dta.studio.ui

import junit.framework.TestCase

/** Feature 075: the round 1 board's drawn icons are in the plugin as light and dark SVGs, 16x16, drawn in the IDE's icon greys. */
class TabIconsTest : TestCase() {
    fun `test every drawn icon has a light and a dark svg`() {
        for (name in TabIcons.names) {
            val light = javaClass.getResource("/icons/tab/$name.svg")?.readText()
            val dark = javaClass.getResource("/icons/tab/${name}_dark.svg")?.readText()
            assertNotNull("$name light", light)
            assertNotNull("$name dark", dark)
            assertTrue(name, light!!.contains("viewBox=\"0 0 16 16\"") && dark!!.contains("viewBox=\"0 0 16 16\""))
            assertTrue("$name light stroke", light.contains("#6C707E"))
            assertTrue("$name dark stroke", dark!!.contains("#CED0D6"))
        }
    }

    fun `test the icons are the ones the boards draw`() {
        assertEquals(
            listOf("refresh", "run", "plus", "minus", "export", "copy", "db", "table", "prefs", "store", "folder", "file",
                "activities", "navigation", "viewmodels", "functions", "memory", "threads", "graph"),
            TabIcons.names,
        )
    }
}
