package io.yamsergey.dta.protocol.answers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 077 FR-002: what a call asked, for the note of an answer that found nothing. Never the plumbing (the connection's own parameters,
 * anything starting with `_`), and, to an agent whose values are redacted (072: a redacted value never appears in any output), not the words
 * of its query line: those say how many words and where it was searched. The structured filters (url, kinds, status, a flow) are what the caller
 * named, and stay named.
 */
object NothingMatched {
    /** Parameters that say how to answer, not what was asked. */
    private val ANSWER_SHAPE = setOf("device", "app", "output", "form", "fields", "limit", "before", "view", "archive", "archiveScope", "ignoreSavedFilters", "redact", "typos", "allRows", "order", "counts")

    /** What the call asked, as `name=value` (a query line's words only when [redacted] is false), or `q: N words` when they are not shown. */
    fun asked(params: JsonObject, redacted: Boolean): List<String> =
        params.filterKeys { it !in ANSWER_SHAPE && !it.startsWith("_") }.map { (k, v) ->
            val text = (v as? JsonPrimitive)?.content ?: v.toString()
            if (k == QUERY_LINE && redacted) "q: ${words(text)} word${if (words(text) == 1) "" else "s"} (not shown: values are redacted for this connection)" else "$k=$text"
        }

    private const val QUERY_LINE = "q"

    private fun words(line: String) = line.trim().split(Regex("\\s+")).count { it.isNotEmpty() }

    /** The statement itself; null when the call named nothing. [where] says the scope searched (`in the app's current run`), [way] the way out. */
    fun note(params: JsonObject, redacted: Boolean, where: String?, way: String): String? {
        val given = asked(params, redacted)
        if (given.isEmpty()) return null
        return "nothing matched ${given.joinToString(", ")}${where?.let { " $it" } ?: ""}; $way"
    }
}
