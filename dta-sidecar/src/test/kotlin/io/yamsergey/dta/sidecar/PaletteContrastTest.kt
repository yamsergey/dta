package io.yamsergey.dta.sidecar

import java.io.File
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The look (feature 081, 2026-12-25): the Catppuccin palette (Latte light, Mocha dark) on Material 3 roles. What marks a
 * selection, and the text and status colours, must read at the contrast the guidelines ask for, in both themes, from the
 * colour files themselves. A selected fill (the pill, a chip, a row) is tonal and soft, as in Material 3; it always comes
 * with a second cue that is checked here at 3:1 or more: the check mark, the 3 dp bar or indicator, the label in the accent.
 */
class PaletteContrastTest {
    private val res = File(System.getProperty("dta.sidecar.res"))

    private fun palette(dir: String): Map<String, String> =
        Regex("""<color name="dta_sidecar_(\w+)">(#[0-9A-Fa-f]{6})</color>""").findAll(File(res, "$dir/colors.xml").readText())
            .associate { it.groupValues[1] to it.groupValues[2] }

    private fun luminance(hex: String): Double {
        val c = listOf(1, 3, 5).map { hex.substring(it, it + 2).toInt(16) / 255.0 }.map { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]
    }

    private fun ratio(a: String, b: String): Double {
        val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    /** Foreground role, background roles, minimum ratio, why. */
    private val pairs = listOf(
        Triple("text", listOf("background", "surface", "bar", "surface2"), 4.5),
        Triple("text_muted", listOf("background", "surface", "bar", "surface2"), 4.5),
        // the selected label of a tab and a link
        Triple("accent", listOf("background"), 4.5),
        // the 3 dp indicator, the bar of a selected row, the check mark, on every surface they sit on
        Triple("accent", listOf("surface", "bar", "surface2", "accent_container"), 3.0),
        // text and icon on the selected fill (pill, chip, segment, row)
        Triple("on_accent_container", listOf("accent_container"), 4.5),
        Triple("on_accent", listOf("accent"), 4.5),
        // a saved filter from the computer: monospace text and a check mark on the tertiary container
        Triple("on_tertiary_container", listOf("tertiary_container"), 4.5),
        // the outline of an unselected chip or segment
        Triple("outline", listOf("background", "surface"), 3.0),
        Triple("error", listOf("background", "surface"), 4.5),
        Triple("status_ok", listOf("background", "surface"), 4.5),
        Triple("status_client", listOf("background", "surface"), 4.5),
        Triple("status_server", listOf("background", "surface"), 4.5),
        Triple("status_socket", listOf("background", "surface"), 4.5),
        Triple("key", listOf("background", "surface", "surface2"), 4.5),
        Triple("string", listOf("background", "surface", "surface2"), 4.5),
        Triple("number", listOf("background", "surface", "surface2"), 4.5),
    )

    private fun check(dir: String) {
        val p = palette(dir)
        val failures = pairs.flatMap { (fg, bgs, min) ->
            bgs.mapNotNull { bg ->
                val a = p[fg] ?: return@mapNotNull "$dir: no colour dta_sidecar_$fg"
                val b = p[bg] ?: return@mapNotNull "$dir: no colour dta_sidecar_$bg"
                val r = ratio(a, b)
                if (r < min) "$dir: $fg $a on $bg $b is %.2f:1, needs $min".format(r) else null
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test fun `light palette (Latte)`() = check("values")

    @Test fun `dark palette (Mocha)`() = check("values-night")

    @Test
    fun `both themes define the same roles`() {
        assertTrue(palette("values").keys == palette("values-night").keys, "only in one theme: ${palette("values").keys.xor(palette("values-night").keys)}")
    }

    private fun Set<String>.xor(other: Set<String>) = (this - other) + (other - this)
}
