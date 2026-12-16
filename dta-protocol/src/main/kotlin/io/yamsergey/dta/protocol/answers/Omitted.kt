package io.yamsergey.dta.protocol.answers

import kotlinx.serialization.Serializable

/**
 * One thing an answer left out (077 data-model "Overview statement"). [kind] says which fields are set:
 * `children` (id, count), `items` (count, next), `gaps` (cause, gapSource, count), `value` (part, count).
 */
@Serializable
data class OmittedItem(
    val kind: String,
    val id: Long? = null,
    val count: Int? = null,
    val next: String? = null,
    val cause: String? = null,
    val gapSource: String? = null,
    val part: String? = null,
    /** `items`: the list of the answer the items were left out of (`threads`, `rows`, …). */
    val list: String? = null,
    /** `value`: the length of the whole text a window was cut from (D-280). */
    val total: Int? = null,
) {
    companion object {
        const val CHILDREN = "children"
        const val ITEMS = "items"
        const val GAPS = "gaps"
        const val VALUE = "value"

        /** `more`: [count] items after the page the call asked for (its limit), not part of that page; [next] is where they begin. */
        const val MORE = "more"

        /** A layout node whose [count] children are not in the answer; open it with `node=<id>`. */
        fun children(id: Long, count: Int) = OmittedItem(CHILDREN, id = id, count = count)

        /** [count] list items not in the answer; [next] is the cursor of the next page. */
        fun items(count: Int, next: String?, list: String? = null) = OmittedItem(ITEMS, count = count, next = next, list = list)

        /** [count] pause gaps of [cause] on [gapSource] excluded from the answer. */
        fun gaps(cause: String, gapSource: String, count: Int) = OmittedItem(GAPS, cause = cause, gapSource = gapSource, count = count)

        /** A value with [count] more elements; open it with `part=<part>`. */
        fun value(part: String, count: Int) = OmittedItem(VALUE, part = part, count = count)
    }
}

/**
 * What an answer left out and how to get it, present only when something was left out. [how] names concrete
 * parameters, one phrase per kind present, and always the `output` file (constitution III: no silent degradation).
 */
@Serializable
data class Omitted(val omitted: List<OmittedItem>, val how: String) {
    companion object {
        /** The statement for [items]; null when nothing was left out. */
        fun of(items: List<OmittedItem>, syntax: Syntax = Syntax.MCP): Omitted? {
            if (items.isEmpty()) return null
            val kinds = items.map { it.kind }.toSet()
            val hows = buildList {
                if (OmittedItem.CHILDREN in kinds) add("open a node with ${syntax.command("layout.tree", "node" to "<id>")}")
                if (OmittedItem.ITEMS in kinds) add("read on from the cursor (next) of the omitted item")
                if (OmittedItem.GAPS in kinds) add("pause gaps are excluded by kinds without timeline/gap; add timeline/gap to kinds to read them")
                if (OmittedItem.VALUE in kinds) add("open a value by its part (the omitted item names it)")
                add("or ${syntax.file} for the whole answer")
            }
            return Omitted(items, hows.joinToString("; "))
        }
    }
}
