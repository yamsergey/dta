package io.yamsergey.dta.studio.data

import io.yamsergey.dta.present.Units

/** The Data tab's actions in its left strip (feature 075). */
enum class DataAction { READ, RUN, PREV, NEXT, ADD, DELETE, UPLOAD, EDIT, SAVE }

/** What the right side of the Data tab shows; the strip follows it. */
enum class DataCard {
    EMPTY, TABLE, PREFS, PROTO, FOLDER, FILE;

    /** The tooltip of [action] on this card, or null when the card has no such action. */
    fun label(action: DataAction): String? = when (action) {
        DataAction.READ -> "Read again"
        DataAction.RUN -> if (this == TABLE) "Run the query (Ctrl+Enter)" else null
        DataAction.PREV -> if (this == TABLE) "Previous page" else null
        DataAction.NEXT -> if (this == TABLE) "Next page" else null
        DataAction.EDIT -> if (this == PROTO) "Replace with JSON…" else null
        DataAction.ADD -> when (this) { TABLE -> "Add a row"; PREFS -> "Add a key…"; FOLDER -> "New folder…"; else -> null }
        DataAction.DELETE -> when (this) { TABLE -> "Delete the selected row…"; PREFS -> "Delete the selected key…"; FOLDER -> "Delete the selected entry…"; FILE -> "Delete this file…"; else -> null }
        DataAction.UPLOAD -> when (this) { FOLDER -> "Upload a file…"; FILE -> "Replace from a file…"; else -> null }
        DataAction.SAVE -> when (this) { TABLE -> "Save as CSV…"; FILE -> "Save to a file…"; else -> null }
    }

    /** The strip's actions now, in order, with their tooltips. */
    fun shown(): List<Pair<DataAction, String>> = DataAction.entries.mapNotNull { a -> label(a)?.let { a to it } }
}

/** Feature 075: the words of the Data tab, with the right numbers (rule 6) and the time of the read (rule 5). */
object DataCaptions {
    const val noStores = "No stores found in this app."

    fun stores(n: Int) = Units.count(n, "store")

    /** "4 columns · 3 rows · read 10:58:12"; a page of a longer result says "100 of 1,204 rows". */
    fun facts(columns: Int, shown: Int, total: Long?, readAt: String): String {
        val rows = when {
            shown == 0 -> "no rows"
            total != null && total > shown -> "${"%,d".format(shown)} of ${"%,d".format(total)} rows"
            else -> Units.count(shown, "row")
        }
        return "${Units.count(columns, "column")} · $rows · read $readAt"
    }

    fun keys(n: Int, readAt: String) = "${if (n == 0) "no keys" else Units.count(n, "key")} · read $readAt"

    fun entries(n: Int, readAt: String) = "${if (n == 0) "no entries" else Units.count(n, "entry", "entries")} · read $readAt"

    /** The rows as CSV (RFC 4180: CRLF, quotes where a comma, quote or line break is). */
    fun csv(columns: List<String>, rows: List<List<String>>): String {
        fun cell(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
        return (listOf(columns) + rows).joinToString("") { r -> r.joinToString(",", transform = ::cell) + "\r\n" }
    }
}
