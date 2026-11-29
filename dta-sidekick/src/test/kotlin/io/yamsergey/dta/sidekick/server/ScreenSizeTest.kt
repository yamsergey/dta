package io.yamsergey.dta.sidekick.server

import kotlin.test.Test
import kotlin.test.assertEquals

class ScreenSizeTest {
    @Test
    fun `the display wins over the application metrics that exclude the system bars`() {
        assertEquals(PxSize(1080, 2400), ScreenSize.pick(real = PxSize(1080, 2400), app = PxSize(1080, 2216)),
            "capture.screen must be the display (D-172: API 37 app metrics 1080x2216)")
    }

    @Test
    fun `without a display the application metrics are used`() {
        assertEquals(PxSize(1080, 2216), ScreenSize.pick(real = null, app = PxSize(1080, 2216)))
    }

    @Test
    fun `without either the size is zero`() {
        assertEquals(PxSize(0, 0), ScreenSize.pick(null, null))
    }
}
