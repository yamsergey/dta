package io.yamsergey.dta.sidecar.ui.kit

/** The size a one-line label needs to fit its room: smaller first, then without its check mark. Pure, so it is tested without a device. */
object FitText {
    class Fit(val sp: Float, val showCheck: Boolean)

    fun fit(available: Float, checkWidth: Float, widthAt: (Float) -> Float, maxSp: Float, minSp: Float): Fit {
        var sp = maxSp
        while (sp >= minSp) {
            if (widthAt(sp) + checkWidth <= available) return Fit(sp, true)
            sp -= 0.5f
        }
        sp = maxSp
        while (sp >= minSp) {
            if (widthAt(sp) <= available) return Fit(sp, false)
            sp -= 0.5f
        }
        return Fit(minSp, false)
    }

    class Common(val sp: Float, val checks: List<Boolean>)

    /**
     * One size for all segments of a control: the smallest any of them needs; each keeps its check mark (a segment with [checkWidth] 0 has none)
     * only if its label still fits with it at that size.
     */
    fun common(rooms: List<Float>, checkWidths: List<Float>, widthsAt: List<(Float) -> Float>, maxSp: Float, minSp: Float): Common {
        val sp = rooms.indices.minOfOrNull { fit(rooms[it], checkWidths[it], widthsAt[it], maxSp, minSp).sp } ?: maxSp
        return Common(sp, rooms.indices.map { checkWidths[it] > 0f && widthsAt[it](sp) + checkWidths[it] <= rooms[it] })
    }
}
