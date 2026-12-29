package io.yamsergey.dta.present.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

enum class NodeKind { OBJECT, ARRAY, STRING, NUMBER, BOOLEAN, NULL, ELEMENT, ATTRIBUTE }

/**
 * One node of a body read as data (feature 022): what Tree and Graph show. [value] is the
 * preview of a leaf (strings quoted, cut at [DataTrees.PREVIEW]); [copyValue] the whole value;
 * [path] JSONPath-like (`$.items[3].price`) or XPath-like (`/feed/entry[2]/@id`).
 */
class DataNode(
    val key: String,
    val kind: NodeKind,
    val value: String?,
    val children: List<DataNode>,
    val path: String,
    val copyValue: String,
) {
    /** The app's size of a list or map read only in part; set by whoever read it, null when all of it is here. */
    var realSize: Int? = null

    /** The node at [segments] below this one (an array's by index, an object's by key); null when there is none. */
    fun at(segments: List<String>): DataNode? = segments.fold(this as DataNode?) { at, segment ->
        if (at?.kind == NodeKind.ARRAY) segment.toIntOrNull()?.let { at.children.getOrNull(it) } else at?.children?.firstOrNull { it.key == segment }
    }

    val container: Boolean get() = children.isNotEmpty() || kind == NodeKind.OBJECT || kind == NodeKind.ARRAY

    /** Has something under it to open: an empty object or array has not (no arrow, no card). */
    val opens: Boolean get() = children.isNotEmpty()

    /** Item counts: `{3}` for an object, `[120]` for an array, `<2>` for an element with children. */
    val summary: String
        get() = when (kind) {
            NodeKind.OBJECT -> "{${realSize ?: children.size}}"
            NodeKind.ARRAY -> "[${realSize ?: children.size}]"
            NodeKind.ELEMENT -> if (children.isEmpty()) value ?: "" else "<${children.size}>"
            else -> value ?: ""
        }

    /** The card title in the graph and the label of the root in the tree. */
    val title: String get() = if (kind == NodeKind.ELEMENT && value != DataTrees.FUNCTION) "<$key>" else key

    // What tree speed search matches: the key and the value.
    override fun toString() = "$key ${value ?: summary}"
}

/** Builds [DataNode] trees from JSON and JSON Lines bodies; null when the text is not one. XML and forms: `MarkupTrees` (dta-present). */
object DataTrees {
    const val PREVIEW = 120

    /** How the app side reads a function value (the sidekick's `Values.FUNCTION`): shown as it is, never quoted. */
    const val FUNCTION = "→ function"
    private val SIMPLE_KEY = Regex("[A-Za-z_$][A-Za-z0-9_$]*")

    /** [functions]: the places of the value that hold a function (`FunctionPlaces`); a body has none. */
    fun json(text: String, functions: Collection<List<String>> = emptyList()): DataNode? {
        val start = text.trimStart().firstOrNull()
        if (start != '{' && start != '[') return null
        val element = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return null
        return json("$", element, "$", emptyList(), functions.toHashSet())
    }

    /** JSON Lines (024): a root array with one element per line. */
    fun jsonLines(text: String): DataNode? {
        val documents = documents(text) ?: return null
        return json("$", JsonArray(documents), "$", emptyList(), emptySet())
    }

    /**
     * The documents of JSON Lines text: two or more non-blank lines, each a JSON object or array;
     * null otherwise (one line is plain JSON; any other line keeps the body text).
     */
    fun documents(text: String): List<JsonElement>? {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size < 2) return null
        return lines.map { line ->
            if (line[0] != '{' && line[0] != '[') return null
            runCatching { Json.parseToJsonElement(line) }.getOrNull() ?: return null
        }
    }

    private fun json(key: String, e: JsonElement, path: String, at: List<String>, functions: Set<List<String>>): DataNode {
        // Where each child is, only when there is a function to find.
        fun under(k: String) = if (functions.isEmpty()) at else at + k
        return when (e) {
            is JsonObject -> DataNode(key, NodeKind.OBJECT, null, e.entries.map { (k, v) -> json(k, v, member(path, k), under(k), functions) }, path, e.toString())
            is JsonArray -> DataNode(key, NodeKind.ARRAY, null, e.mapIndexed { i, v -> json("[$i]", v, "$path[$i]", under("$i"), functions) }, path, e.toString())
            JsonNull -> DataNode(key, NodeKind.NULL, "null", emptyList(), path, "null")
            is JsonPrimitive -> when {
                e.isString && e.content == FUNCTION && at in functions -> DataNode(key, NodeKind.ELEMENT, FUNCTION, emptyList(), path, FUNCTION)
                e.isString -> DataNode(key, NodeKind.STRING, quote(e.content), emptyList(), path, e.content)
                e.booleanOrNull != null -> DataNode(key, NodeKind.BOOLEAN, e.content, emptyList(), path, e.content)
                else -> DataNode(key, NodeKind.NUMBER, e.content, emptyList(), path, e.content)
            }
        }
    }

    fun member(path: String, key: String) =
        if (SIMPLE_KEY.matches(key)) "$path.$key" else "$path[\"${key.replace("\\", "\\\\").replace("\"", "\\\"")}\"]"

    fun quote(s: String): String {
        val cut = if (s.length > PREVIEW) s.take(PREVIEW) + "…" else s
        return "\"" + cut.replace("\n", "⏎") + "\""
    }
}
