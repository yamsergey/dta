package io.yamsergey.dta.studio.toolwindow

/**
 * Feature 075 rule 7: when the window header narrows, the device and app give way first; the dot and the word of
 * the connection state stay whole. Pure arithmetic (pixels), so it is tested without a window.
 */
object HeaderFit {
    const val MIN_COMBO = 56

    data class Plan(val captions: Boolean, val device: Int, val app: Int)

    /**
     * [available] is the header's width; [device] and [app] the widths the combos want; [connection] the state's own width;
     * [captions] the width of the "Device" and "App" words; [gap] the space between parts (there are 3 or 5 parts).
     */
    fun plan(available: Int, device: Int, app: Int, connection: Int, captions: Int, gap: Int, appNeed: Int = 0): Plan {
        if (device + app + connection + captions + 5 * gap <= available) return Plan(true, device, app)
        // The captions go first; then the combos share what the state leaves.
        val room = (available - connection - 3 * gap).coerceAtLeast(2 * MIN_COMBO)
        if (device + app <= room) return Plan(false, device, app)
        // 079: the app is what the person looks for: it keeps what it needs (its package's tail and mark) and the Device combo gives way.
        if (appNeed > 0) {
            val a = minOf(app, maxOf(appNeed, room - device)).coerceAtMost((room - MIN_COMBO).coerceAtLeast(MIN_COMBO))
            val d = (room - a).coerceAtMost(device).coerceAtLeast(MIN_COMBO)
            return Plan(false, d, a.coerceAtLeast(MIN_COMBO))
        }
        val half = room / 2
        val d = when {
            device <= half -> device
            app <= half -> room - app
            else -> half
        }.coerceAtLeast(MIN_COMBO)
        return Plan(false, d, (room - d).coerceAtMost(app).coerceAtLeast(MIN_COMBO))
    }
}
