package io.yamsergey.dta.present.data

import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.ViewModelPart
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * D-270: a property whose lists or maps the sidekick showed only the first page of (200 items). It keeps what the tab has
 * read and merges each next page into the value, so the viewer shows one growing list; each cut list says how many
 * items are left, whether a read is running, or why the last one failed. Nothing here talks to the app: the caller sends
 * the [Request] [begin] returns and hands the answer to [applied] or [failed].
 */
class PagedValue private constructor(private val property: PropertyInfo, initial: JsonElement, cuts: List<Cut>) {
    /** One list or map not read to its end. [segments] is where it is inside the property's value ("3", "tags" for `products[3].tags`). */
    data class Cut(
        val segments: List<String>,
        val part: String,
        val total: Int,
        val read: Int,
        val loading: Boolean = false,
        val error: String? = null,
        /** The property's name, for the label. */
        val property: String = "",
    ) {
        val left: Int get() = total - read
        val page: Int get() = minOf(PAGE, left)
        /** "300 more": what is left, at the list's depth. */
        val moreText: String get() = "$left more"
        val actionText: String get() = "Show next $page"
        val loadingText: String get() = "Reading items $read–${read + page - 1}…"
        /** The reason is one line: a daemon's message may run over several. */
        val errorText: String get() = "Not read: ${error.orEmpty().lineSequence().firstOrNull().orEmpty()}"
        val errorAction: String get() = "Try again"
        /** `products[3].tags`: the list as a path. */
        val label: String get() = (property + segments.joinToString("") { if (it.toIntOrNull() != null) "[$it]" else ".$it" }).removePrefix(".")
    }

    /** What to ask the app for: `runtime.viewmodel part=<part> offset limit`. */
    data class Request(val part: String, val offset: Int, val limit: Int)

    var value: JsonElement = initial
        private set
    var cuts: List<Cut> = cuts
        private set

    /** Where [value] holds a function, the pages read on included. */
    var functions: List<List<String>> = FunctionPlaces.of(property)
        private set

    /** Every list ever cut, by its place, with its true size: a list read to its end still has it to say. */
    private val sizes = LinkedHashMap<List<String>, Pair<String, Int>>()
    init { remember() }
    private fun remember() { cuts.forEach { sizes[it.segments] = it.label to it.total } }

    /** The real size of the property's own list or map (its cut or, once all is read, what it grew to); null when the property is not one. */
    private var rootTotal: Int? = cuts.firstOrNull { it.segments.isEmpty() }?.total
    val rootSize: Int? get() = rootTotal ?: when (val v = value) { is JsonArray -> v.size; is JsonObject -> v.size; else -> null }

    /** The viewer's header start: `products · 500 items, 200 read`, or `products · 500 items` when all is read; [label] alone when the property is no cut list. */
    fun countsLine(label: String): String {
        val total = rootTotal ?: return label
        val root = cuts.firstOrNull { it.segments.isEmpty() } ?: return "$label · $total items"
        return "$label · $total items, ${root.read} read"
    }

    fun begin(i: Int): Request {
        val c = cuts[i]
        cuts = cuts.mapIndexed { n, x -> if (n == i) x.copy(loading = true, error = null) else x }
        return Request(c.part, c.read, c.page)
    }

    fun failed(i: Int, reason: String) {
        cuts = cuts.mapIndexed { n, x -> if (n == i) x.copy(loading = false, error = reason) else x }
    }

    /** Merges [answer]'s page into the value at the cut's place. */
    fun applied(i: Int, answer: ViewModelPart) {
        val c = cuts[i]
        val page = answer.value ?: return failed(i, "the app returned no value at ${c.read}")
        val count = when (page) { is JsonArray -> page.size; is JsonObject -> page.size; else -> 0 }
        if (count == 0) return failed(i, "the app returned no items at ${c.read}")
        value = merge(value, c.segments, page)
        // The page's marks count from the page: in the whole list its items stand after those already read.
        functions = functions + answer.nonValues.orEmpty().map { mark ->
            val index = mark.firstOrNull()?.toIntOrNull()
            c.segments + if (page is JsonArray && index != null) listOf("${index + c.read}") + mark.drop(1) else mark
        }
        val total = answer.total ?: c.total
        val read = c.read + count
        if (c.segments.isEmpty()) rootTotal = total
        cuts = cuts.mapIndexedNotNull { n, x ->
            when {
                n != i -> x
                read >= total -> null
                else -> x.copy(total = total, read = read, loading = false, error = null)
            }
        } + cutsOf(answer.omitted, c.property)
        sizes[c.segments] = c.label to total
        remember()
    }

    /** The first cut list that still has items to read: what the Formatted view's aside speaks of. */
    private val aside: Cut? get() = cuts.firstOrNull()

    /** The true size of each list or map of the value (by [Cut.segments]), also of the property's own list once it is read whole. */
    fun totals(): List<Pair<List<String>, Int>> = buildList {
        rootTotal?.let { add(emptyList<String>() to it) }
        cuts.filter { it.segments.isNotEmpty() }.forEach { add(it.segments to it.total) }
    }

    /** The plugin's summary of what is cut and read: `products: 500 items, 200 read` for each cut list, `products: 500 items` once all is read. */
    fun summaryLines(): List<String> = sizes.map { (segments, size) ->
        val (label, total) = size
        val cut = cuts.firstOrNull { it.segments == segments }
        if (cut == null) "$label: $total items" else "$label: $total items, ${cut.read} read"
    }

    /**
     * The name the aside gives [c]: its path wherever it could be taken for another list (a list inside the value, or one of
     * several pending); null for the value's own list alone, which the header names.
     */
    fun asideName(c: Cut): String? = c.label.takeIf { cuts.size > 1 || c.segments.isNotEmpty() }

    fun asideText(): String? = aside?.let { c -> listOfNotNull(asideName(c), "${c.read} of ${c.total}").joinToString(": ") }
    fun asideAction(): String? = aside?.actionText

    private fun merge(at: JsonElement, segments: List<String>, page: JsonElement): JsonElement {
        if (segments.isEmpty()) return when {
            at is JsonArray && page is JsonArray -> JsonArray(at + page)
            at is JsonObject && page is JsonObject -> JsonObject(at + page)
            else -> at
        }
        val head = segments.first()
        val rest = segments.drop(1)
        return when (at) {
            is JsonArray -> JsonArray(at.mapIndexed { n, e -> if (n.toString() == head) merge(e, rest, page) else e })
            is JsonObject -> JsonObject(at.mapValues { (k, e) -> if (k == head) merge(e, rest, page) else e })
            else -> at
        }
    }

    companion object {
        const val PAGE = 200

        /** The lists [omitted] names with the part that reads on in each (a page's own rest names none). */
        private fun cutsOf(omitted: List<OmittedItem>, property: String): List<Cut> =
            omitted.filter { it.kind == OmittedItem.ITEMS && it.part != null }.mapNotNull { o ->
                val read = o.next?.toIntOrNull() ?: return@mapNotNull null
                // part = <vm id>/<property>/<inside…>
                val parts = o.part!!.split('/').map { it.replace("%2F", "/").replace("%25", "%") }
                Cut(parts.drop(2), o.part!!, read + (o.count ?: 0), read, property = property)
            }

        /**
         * D-270: several properties shown as one value ([value], each property under its name): every list of [parts] not read
         * to its end, at its place in that value, as it stands now. Read on through the property's own paging; null when none is cut.
         */
        fun combined(value: JsonElement, parts: List<Pair<String, PagedValue>>): PagedValue? {
            val cuts = parts.flatMap { (name, p) -> p.cuts.map { it.copy(segments = listOf(name) + it.segments, property = "") } }
            return if (cuts.isEmpty()) null else PagedValue(PropertyInfo("", "", "", value, false), value, cuts)
        }

        /** The paging of [info]; null when nothing of it was cut. */
        fun of(info: PropertyInfo): PagedValue? {
            val cuts = cutsOf(info.omitted.orEmpty(), info.name ?: info.path)
            if (cuts.isEmpty()) return null
            return PagedValue(info, info.value ?: JsonNull, cuts)
        }
    }
}
