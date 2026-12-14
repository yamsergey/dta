package io.yamsergey.dta.mcp

import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Keeps an agent tool result within [maxBytes] (research R8, FR-017): lists are cut at item
 * boundaries, layout trees at a depth, and the result says what was left out and how to get
 * it. Never cuts silently.
 */
class ResultBound(val maxBytes: Int = DEFAULT_MAX_BYTES, private val hits: BoundHits = BoundHits.shared) {

    /** Whether [selected] goes out whole (nothing cut, nothing recorded). */
    fun fits(selected: Selected): Boolean = encode(selected, null).toByteArray().size <= maxBytes

    fun apply(operation: String, selected: Selected): String {
        val full = encode(selected, null)
        val size = full.toByteArray().size
        if (size <= maxBytes) return full
        val result = selected.result as? JsonObject
        val structural = result != null && (
            result["entries"] is JsonArray || result["windows"] is JsonArray || result["matches"] is JsonArray ||
                (result["comparison"] as? JsonObject)?.get("rows") is JsonArray || result["instances"] is JsonArray ||
                (result["fields"] as? JsonObject)?.get("fields") is JsonArray || result["lines"] is JsonArray
            )
        hits.record(operation, size, maxBytes, if (structural) "structural" else "fallback")
        return when {
            result != null && result["entries"] is JsonArray && operation in PAGED -> cutList(selected, result, "entries", "call again with before = next (the page goes on there), or use narrower filters", paged = true)
            result != null && result["entries"] is JsonArray -> cutList(selected, result, "entries", "use limit with before (the page cursor), sinceMs, or narrower filters")
            result != null && result["windows"] is JsonArray -> cutTree(selected, result)
            result != null && result["matches"] is JsonArray -> cutList(selected, result, "matches", "narrow the filter (text, type, resourceId) or search under a rootId")
            result != null && (result["comparison"] as? JsonObject)?.get("rows") is JsonArray -> cutNested(selected, result, "comparison", "rows", "narrow with origin, package or a smaller top; the rows are the biggest changes first, so the ones kept are the largest")
            result != null && result["instances"] is JsonArray -> cutList(selected, result, "instances", "call again with offset = the number of instances kept, and a smaller limit")
            result != null && (result["fields"] as? JsonObject)?.get("fields") is JsonArray -> cutNested(selected, result, "fields", "fields", "leave values off (names, types and lengths only), or read a smaller object")
            result != null && result["lines"] is JsonArray -> cutList(selected, result, "lines", "call again with since set to the last line's seq")
            else -> encode(Selected(selected.selection, tooLarge(operation, size)), null)
        }
    }

    /**
     * [paged]: the list is a network page whose cursor is a row's id (`before`): the cut page's `next`
     * is the last row kept, so the next call goes on at the cut and nothing is skipped (D-049, 071 FR-003).
     */
    private fun cutList(selected: Selected, result: JsonObject, key: String, how: String, paged: Boolean = false): String {
        val items = (result[key] as JsonArray)
        var keep = items.size
        var text: String
        do {
            keep = if (keep > 64) keep * 3 / 4 else keep - 1
            val kept = items.take(keep.coerceAtLeast(0))
            val next = if (paged) (kept.lastOrNull() as? JsonObject)?.get("id") else null
            // D-064: what a page says per row (archive marks, hits, matches, fields) goes with its row.
            val keptIds = if (paged) kept.mapNotNull { ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.content }.toSet() else emptySet()
            val perRow = if (paged) BY_ROW.mapNotNull { k -> (result[k] as? JsonObject)?.let { m -> k to JsonObject(m.filterKeys { it in keptIds }) } }.toMap() else emptyMap()
            val cut = JsonObject(result + (key to JsonArray(kept)) + perRow + (if (next != null) mapOf("next" to next) else emptyMap()))
            text = encode(Selected(selected.selection, cut), truncated("${items.size - keep} of ${items.size} $key (the last ones)", how))
        } while (text.toByteArray().size > maxBytes && keep > 0)
        return text
    }

    /** A list inside one object of the result (`comparison.rows`, `fields.fields`): the same cut, the sibling keys stay. */
    private fun cutNested(selected: Selected, result: JsonObject, outer: String, key: String, how: String): String {
        val inner = result[outer] as JsonObject
        val items = inner[key] as JsonArray
        var keep = items.size
        var text: String
        do {
            keep = if (keep > 64) keep * 3 / 4 else keep - 1
            val cut = JsonObject(result + (outer to JsonObject(inner + (key to JsonArray(items.take(keep.coerceAtLeast(0)))))))
            text = encode(Selected(selected.selection, cut), truncated("${items.size - keep} of ${items.size} $key (the last ones)", how))
        } while (text.toByteArray().size > maxBytes && keep > 0)
        return text
    }

    private fun cutTree(selected: Selected, result: JsonObject): String {
        var depth = 32
        var text: String
        do {
            depth = if (depth > 8) depth - 4 else depth - 1
            var omitted = 0
            fun prune(node: JsonElement, level: Int): JsonElement {
                val obj = node as? JsonObject ?: return node
                val children = obj["children"] as? JsonArray ?: return obj
                if (level >= depth && children.isNotEmpty()) {
                    omitted += count(children)
                    return JsonObject(obj + ("children" to JsonArray(emptyList())) + ("childrenOmitted" to JsonPrimitive(children.size)))
                }
                return JsonObject(obj + ("children" to JsonArray(children.map { prune(it, level + 1) })))
            }
            val windows = (result["windows"] as JsonArray).map { w ->
                val window = w as JsonObject
                JsonObject(window + ("root" to prune(window["root"]!!, 0)))
            }
            val cut = JsonObject(result + ("windows" to JsonArray(windows)))
            text = encode(
                Selected(selected.selection, cut),
                truncated("$omitted nodes deeper than level $depth (marked with childrenOmitted)", "use filters (text, type, resourceId) or rootId to fetch a subtree"),
            )
        } while (text.toByteArray().size > maxBytes && depth > 1)
        return text
    }

    private fun count(nodes: JsonArray): Int = nodes.sumOf { n -> 1 + ((n as? JsonObject)?.get("children") as? JsonArray)?.let(::count).let { it ?: 0 } }

    /**
     * An answer of a shape with no structural cut that does not fit (077 R3): a complete small answer that says so and asks for a file,
     * never a fragment of the text.
     */
    private fun tooLarge(operation: String, bytes: Int) = buildJsonObject {
        put("tooLarge", buildJsonObject { put("bytes", bytes); put("bound", maxBytes) })
        put("how", "$operation's answer is $bytes bytes, over this server's bound of $maxBytes; narrow it (filters, fields, a smaller limit) or give output=<file> to write the whole answer to a file")
    }

    private fun truncated(omitted: String, how: String) = buildJsonObject { put("omitted", omitted); put("how", how) }

    private fun encode(selected: Selected, truncated: JsonObject?): String {
        val base = DtaJson.encodeToJsonElement(Selected.serializer(), selected) as JsonObject
        return DtaJson.encodeToString(JsonObject.serializer(), if (truncated == null) base else JsonObject(base + ("truncated" to truncated)))
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 65_536

        /** Operations whose entries page with `before` = an entry id (feature 069). */
        private val PAGED = setOf("network.list", "network.search")

        /** A network page's maps by row id (NetworkPage, SearchPage): cut with the rows. */
        private val BY_ROW = listOf("archived", "hits", "matches", "fields")

        /** The one reader of `DTA_MCP_MAX_BYTES`, for the stdio and the HTTP server alike. */
        fun fromEnv(env: Map<String, String> = System.getenv(), hits: BoundHits = BoundHits.shared) =
            ResultBound(env["DTA_MCP_MAX_BYTES"]?.toIntOrNull() ?: DEFAULT_MAX_BYTES, hits)
    }
}
