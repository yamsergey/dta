package io.yamsergey.dta.present.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Feature 079 (D1): a value in one line for the Runtime table. An object reads `{4} error null · query "osl" · results [5] ·
 * searching false` (size, then its top-level fields in order: scalars as they are, strings quoted, objects `{k}`, lists
 * `[count]`); a list at the top reads `[n] first, second …`. Cut at the room with "…". Pure; agents' `short` is another thing.
 */
object ValueSummary {
    private const val MAX_FIELDS = 16
    private const val MAX_ELEMENTS = 12
    private const val MAX_STRING = 80

    /**
     * [value] in at most [room] (as [measure] counts it). [realSize] is the app's true size of a list or map that was read
     * in part: it replaces the size of what is held. [fieldSizes] are the same for its fields and elements, by name or index.
     * [functions] are the places of [value] that hold a function (`FunctionPlaces`): they read unquoted.
     */
    fun of(
        value: JsonElement, room: Int = Int.MAX_VALUE, measure: (String) -> Int = { it.length }, realSize: Int? = null, fieldSizes: Map<String, Int> = emptyMap(),
        functions: List<List<String>> = emptyList(),
    ): String = cut(whole(value, realSize, fieldSizes, functions), room, measure)

    private fun whole(value: JsonElement, real: Int?, sizes: Map<String, Int>, functions: List<List<String>>): String = when (value) {
        is JsonObject -> "{${real ?: value.size}}" + if (value.isEmpty()) "" else " " + value.entries.take(MAX_FIELDS).joinToString(" · ") { (k, v) -> "$k ${leaf(v, sizes[k], listOf(k) in functions)}" } +
            if (value.size > MAX_FIELDS) " · …" else ""
        is JsonArray -> "[${real ?: value.size}]" + if (value.isEmpty()) "" else " " + value.take(MAX_ELEMENTS).mapIndexed { i, e -> leaf(e, sizes["$i"], listOf("$i") in functions) }.joinToString(", ") +
            if (value.size > MAX_ELEMENTS) " …" else ""
        is JsonPrimitive -> scalar(value, emptyList<String>() in functions)
    }

    /** A field's or element's value: a scalar as it is, a collection by its size. */
    private fun leaf(v: JsonElement, real: Int?, function: Boolean): String = when (v) {
        is JsonObject -> "{${real ?: v.size}}"
        is JsonArray -> "[${real ?: v.size}]"
        is JsonPrimitive -> scalar(v, function)
    }

    private fun scalar(p: JsonPrimitive, function: Boolean): String {
        if (!p.isString || function && p.content == io.yamsergey.dta.present.network.DataTrees.FUNCTION) return p.content
        val long = p.content.length > MAX_STRING
        val quoted = JsonPrimitive(if (long) p.content.take(MAX_STRING) else p.content).toString()
        return if (long) quoted.dropLast(1) + "…\"" else quoted
    }

    /** [text] cut at its end with "…" so it fits [room]; whole when it fits. */
    fun cut(text: String, room: Int, measure: (String) -> Int): String {
        if (measure(text) <= room) return text
        var lo = 0
        var hi = text.length - 1
        // The longest prefix that still fits with the ellipsis after it.
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (measure(text.take(mid).trimEnd() + "…") <= room) lo = mid else hi = mid - 1
        }
        return text.take(lo).trimEnd() + "…"
    }
}
