package io.yamsergey.dta.sidecar.ui.kit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Material 3 type scale the sidecar uses (the approved mockup's table, 2026-12-25). */
class TypeScaleTest {
    @Test
    fun `the scale of the mockup`() {
        assertEquals(TypeScale.Style(22f, false), TypeScale.TitleLarge)
        assertEquals(TypeScale.Style(16f, false), TypeScale.BodyLarge)
        assertEquals(TypeScale.Style(14f, false), TypeScale.BodyMedium)
        assertEquals(TypeScale.Style(12f, false), TypeScale.BodySmall)
        assertEquals(TypeScale.Style(14f, true), TypeScale.LabelLarge)
        assertEquals(TypeScale.Style(12f, true), TypeScale.LabelMedium)
        assertEquals(TypeScale.Style(16f, true), TypeScale.TitleMedium)
    }

    @Test
    fun `an odd size is snapped to the scale, bold to Medium`() {
        assertEquals(TypeScale.BodySmall, TypeScale.of(12.5f, bold = false))
        assertEquals(TypeScale.BodyMedium, TypeScale.of(13f, bold = false))
        assertEquals(TypeScale.BodyMedium, TypeScale.of(13.5f, bold = false))
        assertEquals(TypeScale.BodyLarge, TypeScale.of(15f, bold = false))
        assertEquals(TypeScale.LabelLarge, TypeScale.of(13f, bold = true))
        assertEquals(TypeScale.TitleMedium, TypeScale.of(16f, bold = true))
        assertEquals(TypeScale.TitleLarge, TypeScale.of(18f, bold = false))
    }

    @Test
    fun `every size it returns is on the scale`() {
        val sizes = setOf(11f, 12f, 14f, 16f, 22f, 24f)
        (10..26).forEach { s -> listOf(false, true).forEach { b -> assertTrue(TypeScale.of(s.toFloat(), b).sp in sizes, "$s $b") } }
    }
}
