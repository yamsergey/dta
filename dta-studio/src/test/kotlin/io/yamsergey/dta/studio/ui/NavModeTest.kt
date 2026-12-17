package io.yamsergey.dta.studio.ui

import junit.framework.TestCase

/** Feature 075 rule 2: below 700 px the navigation is a combo; a window not yet laid out is wide. */
class NavModeTest : TestCase() {
    fun `test narrow starts below 700 px`() {
        assertFalse(NavMode.narrow(700))
        assertTrue(NavMode.narrow(699))
        assertTrue(NavMode.narrow(420))
    }

    fun `test a window not yet laid out is wide`() {
        assertFalse(NavMode.narrow(0))
    }

    fun `test the plugin without DTA says so once, by what the tab reads`() {
        val none = io.yamsergey.dta.present.context.ContextState(connection = io.yamsergey.dta.present.context.Connection.NO_DTA, app = "com.android.launcher3")
        assertEquals("No stores to read: this app has no DTA.", Unavailable.reason(none, "stores to read"))
        val connected = none.copy(connection = io.yamsergey.dta.present.context.Connection.CONNECTED)
        assertNull(Unavailable.reason(connected, "stores to read"))
        assertEquals("Choose an app with DTA inside.", Unavailable.reason(connected.copy(app = null), "stores to read"))
    }
}
