package io.yamsergey.dta.sidecar.ui.kit

/** The Material 3 type scale on platform text: sizes in sp, Regular (400) or Medium (500, `sans-serif-medium`). */
object TypeScale {
    data class Style(val sp: Float, val medium: Boolean)

    val TitleLarge = Style(22f, false)
    val HeadlineSmall = Style(24f, false)
    val TitleMedium = Style(16f, true)
    val TitleSmall = Style(14f, true)
    val BodyLarge = Style(16f, false)
    val BodyMedium = Style(14f, false)
    val BodySmall = Style(12f, false)
    val LabelLarge = Style(14f, true)
    val LabelMedium = Style(12f, true)
    val LabelSmall = Style(11f, true)

    /** The scale's style for an ad hoc size: the nearest size on the scale; [bold] asks for Medium. */
    fun of(sp: Float, bold: Boolean): Style {
        val size = when {
            sp <= 11.5f -> 11f
            sp <= 12.9f -> 12f
            sp <= 14.9f -> 14f
            sp <= 17f -> 16f
            sp <= 20f -> 22f
            else -> 24f
        }
        return Style(size, bold)
    }
}
