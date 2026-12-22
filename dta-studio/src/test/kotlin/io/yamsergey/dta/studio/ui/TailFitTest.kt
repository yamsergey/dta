package io.yamsergey.dta.studio.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 079 P1: a package is shortened to its last segments first, so the app stays identifiable; only then is the last segment cut. */
class TailFitTest {
    private val pkgs = listOf(
        "io.yamsergey.dta.fixture.channel", "io.yamsergey.dta.fixture.plain", "io.yamsergey.dta.apps.weather.hilt",
        "io.yamsergey.dta.apps.weather.metro", "io.yamsergey.dta.apps.broker.koin",
    )
    private val measure = { s: String -> s.length }

    @Test
    fun `whole when it fits, then leading segments go, the last segment stays`() {
        val p = "io.yamsergey.dta.apps.weather.hilt"
        assertEquals(p, ClassNameFit.tail(p, measure, 34))
        assertEquals("…dta.apps.weather.hilt", ClassNameFit.tail(p, measure, 22))
        assertEquals("…weather.hilt", ClassNameFit.tail(p, measure, 13))
        assertEquals("…hilt", ClassNameFit.tail(p, measure, 12 - 7))
    }

    @Test
    fun `below the last segment, the last segment is cut from its start, never from its end, never empty`() {
        assertEquals("…lt", ClassNameFit.tail("io.yamsergey.dta.apps.weather.hilt", measure, 3))
        assertEquals("…nnel", ClassNameFit.tail("io.yamsergey.dta.fixture.channel", measure, 5))
        for (p in pkgs) for (w in 1..40) {
            val t = ClassNameFit.tail(p, measure, w)
            assertTrue(t.isNotEmpty() && t.length <= maxOf(w, 1), "$p $w: $t")
            assertTrue(!t.endsWith("…") || t == "…", "$p $w: never cut from the end: $t")
            if (w >= p.substringAfterLast('.').length + 1) assertTrue(t.endsWith(p.substringAfterLast('.')), "$p $w: the last segment stays whole: $t")
        }
    }
}
