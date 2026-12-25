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
}
