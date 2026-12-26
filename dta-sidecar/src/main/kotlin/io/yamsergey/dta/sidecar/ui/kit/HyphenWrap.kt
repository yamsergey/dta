package io.yamsergey.dta.sidecar.ui.kit

/**
 * A name that is wider than its column, broken after its hyphens ("strict-transport-" / "security") instead of inside a word, where the
 * platform would break it. A part with no hyphen that is still too wide is left to the platform. Pure.
 */
object HyphenWrap {
    fun wrap(name: String, room: Int, measure: (String) -> Int): String {
        if (measure(name) <= room) return name
        val lines = ArrayList<String>()
        var line = ""
        for (part in name.split(Regex("(?<=-)"))) {
            if (line.isNotEmpty() && measure(line + part) > room) { lines += line; line = part } else line += part
        }
        lines += line
        return lines.joinToString("\n")
    }
}
