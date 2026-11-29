package io.yamsergey.dta.sidekick.server

/** Pixel size of a display. */
internal data class PxSize(val width: Int, val height: Int)

/**
 * capture.screen is the display (spec 002 FR-007: one coordinate space, root bounds = screen). The application
 * context's resources metrics are NOT the display from API 37 on: they exclude the system bars (2216 of 2400).
 */
internal object ScreenSize {
    fun pick(real: PxSize?, app: PxSize?): PxSize = real ?: app ?: PxSize(0, 0)
}
