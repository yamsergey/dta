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

    fun `test a paused app says paused and what comes back, with the line about network history`() {
        val paused = io.yamsergey.dta.present.context.ContextState(connection = io.yamsergey.dta.present.context.Connection.PAUSED, app = "com.example.shop")
        assertEquals("The app is paused by Android in the background. Its objects come back when you open the app.", Unavailable.reason(paused, Unavailable.OBJECTS, comes = "objects"))
        assertEquals("The app is paused by Android in the background. Its data come back when you open the app.", Unavailable.reason(paused, "stores to read", comes = "data"))
        assertEquals("Network history stays readable meanwhile.", Unavailable.hint(paused))
        assertNull(Unavailable.hint(paused.copy(connection = io.yamsergey.dta.present.context.Connection.CONNECTED)))
        assertNull(Unavailable.reason(paused.copy(connection = io.yamsergey.dta.present.context.Connection.CONNECTED), "stores to read", comes = "data"))
    }

    /** 2026-12-24: the Runtime sentence says "No objects to read: ..."; Data keeps "No stores to read: ...". */
    fun `test the runtime sentence names the objects, the data sentence the stores`() {
        val none = io.yamsergey.dta.present.context.ContextState(device = "d", app = "a", connection = io.yamsergey.dta.present.context.Connection.NO_DTA)
        assertEquals("No objects to read: this app has no DTA.", Unavailable.reason(none, Unavailable.OBJECTS))
        assertEquals("No stores to read: this app has no DTA.", Unavailable.reason(none, Unavailable.STORES))
    }
}
