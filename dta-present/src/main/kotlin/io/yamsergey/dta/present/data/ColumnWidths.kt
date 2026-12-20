package io.yamsergey.dta.present.data

/**
 * Feature 079 (E1): the width of each column of a Data table. A column is as wide as its header or its widest cell among the
 * first [MAX_ROWS] rows, within [min] and [cap]; when the columns together are narrower than the window ([viewport]), the
 * column with the widest content takes the rest (it may pass the cap); when they are wider nothing shrinks: the table scrolls
 * sideways. [measure] gives a text's width with the cell's padding. Pure.
 */
object ColumnWidths {
    const val MAX_ROWS = 200

    fun fit(headers: List<String>, rows: List<List<String>>, measure: (String) -> Int, min: Int, cap: Int, viewport: Int): List<Int> {
        if (headers.isEmpty()) return emptyList()
        val shown = rows.take(MAX_ROWS)
        val natural = headers.indices.map { c -> maxOf(measure(headers[c]), shown.maxOfOrNull { r -> r.getOrNull(c)?.let(measure) ?: 0 } ?: 0) }
        val widths = natural.map { it.coerceIn(min, cap) }.toMutableList()
        val spare = viewport - widths.sum()
        if (viewport > 0 && spare > 0) {
            val widest = natural.indices.maxByOrNull { natural[it] }!!
            // maxByOrNull keeps the first of equals.
            widths[widest] += spare
        }
        return widths
    }
}
