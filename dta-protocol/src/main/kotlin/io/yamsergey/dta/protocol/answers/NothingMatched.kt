package io.yamsergey.dta.protocol.answers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 077 FR-002: what a call asked, for the note of an answer that found nothing. Never the plumbing (the connection's own parameters,
 * anything starting with `_`), and, to an agent whose values are redacted (072: a redacted value never appears in any output), not the free text
 * the caller typed (the query line, a url, a host, a body or header text, a pattern): those are named by field, "url: given, not shown", the
 * query line with its number of words. The structured values (kinds, status, method, a flow, a class) stay named.
 */
object NothingMatched {
    /** Parameters that say how to answer, not what was asked. */
    private val ANSWER_SHAPE = setOf("device", "app", "output", "form", "fields", "limit", "before", "view", "archive", "archiveScope", "ignoreSavedFilters", "redact", "typos", "allRows", "order", "counts")

    /** What the call asked, as `name=value` (a query line's words only when [redacted] is false), or `q: N words` when they are not shown. */
    fun asked(params: JsonObject, redacted: Boolean): List<String> =
        params.filterKeys { it !in ANSWER_SHAPE && !it.startsWith("_") }.map { (k, v) ->
            val text = (v as? JsonPrimitive)?.content ?: (v as? kotlinx.serialization.json.JsonArray)?.joinToString(",") { (it as? JsonPrimitive)?.content ?: it.toString() } ?: v.toString()
            when {
                !redacted || k !in FREE_TEXT -> "$k=$text"
                k == QUERY_LINE -> queryLine(text)
                else -> "$k: given, not shown"
            }
        }

    private const val QUERY_LINE = "q"

    /** What a caller types as text to find: it can carry a secret (a token in a url, a header value, a body word), so it is not echoed to a redacted connection. */
    private val FREE_TEXT = setOf(
        QUERY_LINE, "url", "uri", "host", "bodyContains", "requestContains", "responseContains", "bodyPattern", "requestPattern", "responsePattern",
        "headerValue", "topic", "envelopeType", "connection",
    )

    /** The query line's structured filters (`status:404`, `-method:GET`) stay named; its words and free-text filters are counted and not shown. */
    private fun queryLine(line: String): String {
        val tokens = line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val structured = tokens.filter { t -> t.removePrefix("-").substringBefore(':', "").let { key -> ':' in t && key in STRUCTURED_KEYS } }
        val n = tokens.size - structured.size
        val hidden = if (n == 0) null else "$n word${if (n == 1) "" else "s"}"
        // name=value, as the other filters of the note are named; a query line's `status:404` is never repeated as typed.
        val named = structured.joinToString(" ") { it.replaceFirst(':', '=') }
        return listOfNotNull(hidden?.let { "q: $it, not shown" }, named.takeIf { it.isNotEmpty() }).joinToString(", ")
    }

    /** Keys of the query line whose values are what the caller chose from a fixed set or a number, not text to find. */
    private val STRUCTURED_KEYS = setOf("status", "method", "dir", "frame", "kind", "source", "has", "run", "since", "until", "duration", "size", "typos")

    private fun words(line: String) = line.trim().split(Regex("\\s+")).count { it.isNotEmpty() }

    /**
     * D-301: the scope a network answer read, in words (one place, for every connection and for a streamed or a plain answer): the app's current
     * run by default; with the archive switch, or `archiveScope` all, the whole archive; another explicit scope, that part of it.
     */
    fun scopeText(archive: Boolean, explicit: String?): String = when {
        explicit == "all" -> "in the whole archive"
        explicit != null -> "in the archive part $explicit"
        archive -> "in the whole archive"
        else -> "in the app's current run"
    }

    /** The statement itself; null when the call named nothing. [where] says the scope searched (`in the app's current run`), [way] the way out. */
    /** 081 (D-430): the list a note points to, with the call's archive options: without them it is the current run's, which a stopped app refuses. */
    fun listKeeping(params: JsonObject, syntax: Syntax): String {
        fun value(name: String) = (params[name] as? JsonPrimitive)?.content
        val kept = value("archiveScope")?.let { syntax.flag("network.list", "archiveScope", it) }
            ?: if (value("archive") == "true") syntax.flag("network.list", "archive", "true") else null
        val op = syntax.op("network.list")
        return when {
            kept == null -> op
            syntax.cli -> "${op.removeSuffix("`")} $kept`"
            else -> "$op with $kept"
        }
    }

    fun note(params: JsonObject, redacted: Boolean, where: String?, way: String): String? {
        val given = asked(params, redacted)
        if (given.isEmpty()) return null
        return "nothing matched ${given.joinToString(", ")}${where?.let { " $it" } ?: ""}; $way"
    }
}
