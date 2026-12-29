package io.yamsergey.dta.present.data

/**
 * Feature 079 (E1): the width of each column of a Data table. A column is as wide as its header or its widest cell among the
 * first [MAX_ROWS] rows, within [min] and [cap]; when the columns together are narrower than the window ([viewport]), the
 * column with the widest content takes the rest (it may pass the cap); when they are wider nothing shrinks: the table scrolls
 * sideways. With `rest` one column takes what the others leave, and `yields` gives way to keep it in sight. [measure] gives a text's width with the cell's padding. Pure.
 */
object ColumnWidths {
    const val MAX_ROWS = 200

    fun fit(
        headers: List<String>, rows: List<List<String>>, measure: (String) -> Int, min: Int, cap: Int, viewport: Int,
        /** The width column [i]'s header asks for, when it is not drawn like a cell. */
        header: (Int) -> Int = { measure(headers[it]) },
        /**
         * A column whose cells are made to the width they get (a summary cut with "…"): it takes exactly what the others leave of
         * the window, never wider than what shows; [min] when that is less.
         */
        rest: Int? = null,
        /** The column that gives way when the others leave [rest] no more than [min] of the window: cut, never under [min]. */
        yields: Int? = null,
    ): List<Int> {
        if (headers.isEmpty()) return emptyList()
        val shown = rows.take(MAX_ROWS)
        val content = headers.indices.map { c -> shown.maxOfOrNull { r -> r.getOrNull(c)?.let(measure) ?: 0 } ?: 0 }
        val widths = headers.indices.map { c -> maxOf(header(c), content[c]).coerceIn(min, cap) }.toMutableList()
        if (rest != null && viewport > 0) {
            if (yields != null) widths[yields] = maxOf(min, minOf(widths[yields], viewport - (widths.sum() - widths[yields] - widths[rest]) - min))
            widths[rest] = maxOf(min, viewport - (widths.sum() - widths[rest]))
            return widths
        }
        val spare = viewport - widths.sum()
        if (viewport > 0 && spare > 0) {
            // The cells decide, not the headers (a Type column's header is no reason to widen it); no cells, the headers.
            val widest = headers.indices.maxByOrNull { if (shown.isEmpty()) header(it) else content[it] }!!
            // maxByOrNull keeps the first of equals.
            widths[widest] += spare
        }
        return widths
    }
}
