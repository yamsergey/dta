package io.yamsergey.dta.cli.format

/**
 * The lines of a watch that say something new. The app writes an entry again as it learns about it (the request's body,
 * the response's headers) while its line reads the same; each line starts with the entry's id, and the last line of the
 * [keep] most recent entries is remembered.
 */
class ChangedLines(private val keep: Int = 2_000) {
    private val last = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > keep
    }

    fun isNew(line: String): Boolean = last.put(line.substringBefore("  "), line) != line
}
