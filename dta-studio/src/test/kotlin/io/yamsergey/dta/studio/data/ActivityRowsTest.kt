package io.yamsergey.dta.studio.data

import io.yamsergey.dta.protocol.data.ActivityInfo
import io.yamsergey.dta.protocol.data.FragmentInfo
import io.yamsergey.dta.protocol.data.RuntimeActivities
import junit.framework.TestCase

/** Feature 075 (R4): activities are rows with their fragments below, not a text dump. */
class ActivityRowsTest : TestCase() {
    private val report = RuntimeActivities(
        4242, "app",
        listOf(
            ActivityInfo("a1", "app.MainActivity", "resumed", 7, focused = true, intent = "act=MAIN", fragments = listOf(
                FragmentInfo("app.ui.CartFragment", tag = "cart", state = "resumed", visible = true,
                    children = listOf(FragmentInfo("app.ui.BannerFragment", state = "started"))),
            )),
            ActivityInfo("a2", "app.SettingsActivity", "stopped", 7),
        ),
    )

    fun `test an activity is a row, its fragments rows below it, nested ones deeper`() {
        val rows = ActivityRows.of(report)
        assertEquals(listOf("MainActivity", "CartFragment", "BannerFragment", "SettingsActivity"), rows.map { it.name })
        assertEquals(listOf(0, 1, 2, 0), rows.map { it.depth })
        assertEquals(listOf("resumed", "resumed", "started", "stopped"), rows.map { it.state })
        assertEquals("7", rows[0].task)
        assertEquals("focused · act=MAIN", rows[0].details)
        assertEquals("#cart · visible", rows[1].details)
        assertEquals("", rows[3].details)
    }

    fun `test no activity is no row`() {
        assertEquals(emptyList<ActivityRows.Row>(), ActivityRows.of(RuntimeActivities(1, "app", emptyList())))
    }
}
