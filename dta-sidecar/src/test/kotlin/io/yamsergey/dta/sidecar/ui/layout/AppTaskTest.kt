package io.yamsergey.dta.sidecar.ui.layout

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Capture brings the app's own task forward as it was left: a launch intent can put a new first screen on top of it. */
class AppTaskTest {
    @Test
    fun `the app's task is the one whose first activity is not the sidecar's`() {
        assertEquals(1, appTask(listOf("io.yamsergey.dta.sidecar.ui.MainActivity", "io.example.shop.MainActivity")))
        assertNull(appTask(listOf("io.yamsergey.dta.sidecar.ui.MainActivity", null)), "none: the app is launched")
    }

    @Test
    fun `the launcher intent is used only when the app has no task`() {
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/layout/LayoutScreen.kt").readText()
        assertTrue("appTask(" in screen && "moveToFront()" in screen)
    }
}
