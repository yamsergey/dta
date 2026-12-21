package io.yamsergey.dta.present.network

/**
 * Feature 079 (V1): a frame's name in the room there is. The method is never cut: the class shrinks in the middle
 * (`OkHttpCl…Establisher.establishConnection`); if even that does not fit the name wraps onto a second line (the class, a dot,
 * then the method). A name with no class, or a method wider than the room alone, ends in an ellipsis. Pure.
 */
object FrameNameFit {
    private const val MIN_CLASS = 5

    fun fit(name: String, measure: (String) -> Int, room: Int): List<String> {
        if (measure(name) <= room) return listOf(name)
        val dot = name.indexOf('.')
        if (dot <= 0) return listOf(end(name, measure, room))
        val cls = name.substring(0, dot)
        val method = name.substring(dot + 1)
        val shortest = middle(cls, measure, room - measure(".$method"))
        if (shortest != null && shortest.length >= MIN_CLASS.coerceAtMost(cls.length)) return listOf("$shortest.$method")
        val first = middle(cls, measure, room - measure(".")) ?: end(cls, measure, room - measure(".")).dropLast(1)
        return listOf("$first.", if (measure(method) <= room) method else end(method, measure, room))
    }

    /** A link `File.kt:42`: the extension and the line stay, the file name shrinks in the middle. */
    fun link(text: String, measure: (String) -> Int, room: Int): String {
        if (measure(text) <= room) return text
        val dot = text.indexOf('.')
        if (dot <= 0) return end(text, measure, room)
        val stem = text.substring(0, dot)
        val rest = text.substring(dot)
        return middle(stem, measure, room - measure(rest))?.let { it + rest } ?: end(text, measure, room)
    }

    /** [text] with its middle replaced by "…" so it measures at most [room]; null when no such form keeps at least a few letters at each end. */
    private fun middle(text: String, measure: (String) -> Int, room: Int): String? {
        if (measure(text) <= room) return text
        for (drop in 1..(text.length - 2)) {
            val from = ((text.length - drop) * 2 / 5).coerceAtLeast(1)
            val candidate = text.substring(0, from) + "…" + text.substring(from + drop)
            if (measure(candidate) <= room) return candidate
        }
        return null
    }

    private fun end(text: String, measure: (String) -> Int, room: Int): String {
        if (measure(text) <= room) return text
        for (n in text.length - 1 downTo 1) {
            val c = text.take(n).trimEnd() + "…"
            if (measure(c) <= room) return c
        }
        return "…"
    }
}
