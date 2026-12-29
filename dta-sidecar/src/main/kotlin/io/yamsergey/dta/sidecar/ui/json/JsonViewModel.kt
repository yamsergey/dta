package io.yamsergey.dta.sidecar.ui.json

import io.yamsergey.dta.present.data.FunctionPlaces
import io.yamsergey.dta.present.data.PagedValue
import io.yamsergey.dta.present.data.ValueSummary
import io.yamsergey.dta.present.network.DataGraph
import io.yamsergey.dta.present.network.DataNode
import io.yamsergey.dta.present.network.GraphCut
import io.yamsergey.dta.present.network.DataTrees
import io.yamsergey.dta.present.network.GraphLayout
import io.yamsergey.dta.present.network.NodeKind
import io.yamsergey.dta.present.network.PrettyJson
import io.yamsergey.dta.sidecar.settings.JsonMode
import io.yamsergey.dta.sidecar.settings.SidecarSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Where the whole graph sits in a view: [scale] and the offset of its top left corner, so it fits and is centred. */
data class Fit(val scale: Float, val dx: Float, val dy: Float)

/**
 * A JSON value in three modes (feature 081, FR-020), as in the plugin: Formatted, Tree with counts and summaries,
 * Graph with a card per object or array. The mode is remembered; a scalar (or text that is not JSON) has Formatted
 * only. [measure] gives a text's width in pixels for the graph's cards (`Paint.measureText` on the phone).
 */
class JsonViewModel(
    private val text: String,
    private val settings: SidecarSettings?,
    private val measure: (String) -> Int,
    /** Leaves shown in other words than their JSON: the node's path to the text (a ViewModel's reference, "→ Net"). */
    private val labels: Map<String, String> = emptyMap(),
    /** The Tree's object and list rows below the root read as one line of what is in them (a ViewModel's state, FR-051). */
    private val summaries: Boolean = false,
    /** The real sizes of lists the text holds only the first page of, by their place below the root (names and indexes). */
    totals: List<Pair<List<String>, Int>> = emptyList(),
    /** The lists and maps the text holds only the start of: each says so at its end and offers the rest. */
    mores: List<More> = emptyList(),
    /** The places of the value that hold a function (a ViewModel's state): drawn as one. */
    private val functions: List<List<String>> = emptyList(),
) {
    /**
     * A cut list or map at [at] (names and indexes below the root): [text] says how much is shown and left, or the running read, or why it failed; [action] reads on
     * (none while reading), [id] names it to whoever reads, [copyNote] is what a copy of it holds.
     */
    class More(
        val at: List<String>, val text: String, val action: String?, val id: Any, val copyNote: String,
        /** The list's path (`state.groups[220].entries`), said where the line stands away from the list; null: the line is at it. */
        val name: String? = null,
    ) {
        /** What stands before the action in the Tree and Formatted, as the Graph's row reads: joined by "·". */
        val before: String get() = if (action == null) text else "$text ·"

        /** The line above Formatted, away from the list's end: it says which list it is about. */
        val above: String get() = if (name == null) before else "$name: $before"
    }

    /** The value as a tree; null when [text] is not an object or an array. */
    val root: DataNode? = (DataTrees.json(text, functions) ?: DataTrees.jsonLines(text))?.let(::labelled)

    private fun labelled(node: DataNode): DataNode {
        if (labels.isEmpty()) return node
        val label = labels[node.path]
        return if (label != null) DataNode(node.key, NodeKind.ELEMENT, label, emptyList(), node.path, node.copyValue)
        else DataNode(node.key, node.kind, node.value, node.children.map(::labelled), node.path, node.copyValue)
    }

    private val totalOf: Map<String, Int> = totals.mapNotNull { (segments, total) -> root?.at(segments)?.also { it.realSize = total }?.let { it.path to total } }.toMap()

    private val moreAt: Map<String, More> = mores.mapNotNull { m -> root?.at(m.at)?.let { it.path to m } }.toMap()

    /** The cut lists to offer outside the tree (Formatted), the first one first. */
    val mores: List<More> get() = moreAt.values.toList()

    /** What a copy of [node] leaves out, a line per cut list in it. */
    fun cutNotes(node: DataNode): List<String> =
        moreAt.filterKeys { it == node.path || it.startsWith(node.path + ".") || it.startsWith(node.path + "[") }.values.map { it.copyNote }

    /** The Tree row's text. */
    fun summary(node: DataNode): String =
        if (!summaries || node.path == "$" || (node.kind != NodeKind.OBJECT && node.kind != NodeKind.ARRAY)) node.summary
        else ValueSummary.of(Json.parseToJsonElement(node.copyValue), realSize = totalOf[node.path],
            fieldSizes = node.children.mapIndexedNotNull { i, c -> totalOf[c.path]?.let { (c.key.takeIf { _ -> node.kind == NodeKind.OBJECT } ?: "$i") to it } }.toMap(),
            functions = node.children.mapIndexedNotNull { i, c -> listOf(if (node.kind == NodeKind.OBJECT) c.key else "$i").takeIf { c.kind == NodeKind.ELEMENT && c.value == DataTrees.FUNCTION } })

    val modes: List<JsonMode> = if (root == null) listOf(JsonMode.FORMATTED) else JsonMode.entries

    var mode: JsonMode = settings?.jsonMode?.takeIf { it in modes } ?: JsonMode.FORMATTED
        private set

    /** The text indented; as it came when it does not parse. */
    val formatted: String by lazy {
        val source = if (functions.isEmpty()) text else FunctionPlaces.marked(Json.parseToJsonElement(text), functions).toString()
        FunctionPlaces.unquoted(if (moreAt.isEmpty()) PrettyJson.format(source) ?: source else marked(source, mores))
    }

    /** The text with a line at the end of each cut list, so that none closes as if it were whole. */
    private fun marked(source: String, mores: List<More>): String {
        fun mark(value: JsonElement, at: List<String>, mark: String): JsonElement {
            val head = at.firstOrNull()
            return when (value) {
                is JsonArray -> if (head == null) JsonArray(value + JsonPrimitive(mark)) else JsonArray(value.mapIndexed { i, e -> if (i.toString() == head) mark(e, at.drop(1), mark) else e })
                is JsonObject -> if (head == null) JsonObject(value + (mark to JsonPrimitive(""))) else JsonObject(value.mapValues { (k, e) -> if (k == head) mark(e, at.drop(1), mark) else e })
                else -> value
            }
        }
        var tree = Json.parseToJsonElement(source)
        // Deepest first: a mark added to a list does not move the items the other paths name.
        mores.forEachIndexed { i, m -> tree = mark(tree, m.at, "$MARK$i") }
        val pretty = PrettyJson.format(tree.toString()) ?: tree.toString()
        return Regex("""(?m)^( *)"$MARK(\d+)"(?:: "")?""").replace(pretty) { "${it.groupValues[1]}… ${mores[it.groupValues[2].toInt()].text}" }
    }

    /** A mode the value has is chosen and remembered; one it has not is ignored. */
    fun select(next: JsonMode) {
        if (next !in modes) return
        mode = next
        settings?.jsonMode = next
    }

    /** What is open in the Tree and in the Graph (null cards: the usual ones), for a model built again from the same text. */
    class State(val open: Set<String>, val cards: Set<String>?)

    fun state(): State = State(open.toSet(), cards)

    fun restore(state: State) {
        open.clear()
        open += state.open
        cards = state.cards
    }

    // ---- Tree

    /** One visible row of the tree; with [more] it is the end of [node]'s cut list, not a value. */
    data class TreeRow(val node: DataNode, val depth: Int, val expanded: Boolean, val more: More? = null)

    private val open = LinkedHashSet<String>().also { s -> root?.let { s += it.path } }

    fun treeRows(): List<TreeRow> {
        val top = root ?: return emptyList()
        val rows = ArrayList<TreeRow>()
        fun walk(node: DataNode, depth: Int) {
            val expanded = node.path in open
            rows += TreeRow(node, depth, expanded)
            if (!expanded) return
            node.children.forEach { walk(it, depth + 1) }
            moreAt[node.path]?.let { rows += TreeRow(node, depth + 1, false, it) }
        }
        walk(top, 0)
        return rows
    }

    fun toggle(path: String) {
        if (!open.add(path)) open.remove(path)
    }

    fun expandAll() {
        open.clear()
        fun walk(node: DataNode) { if (node.container) { open += node.path; node.children.forEach(::walk) } }
        root?.let(::walk)
    }

    fun collapseAll() {
        open.clear()
    }

    /** Takes over what is open in [old], the same value with less of it read; new items open as the last one before them was. */
    fun adopt(old: JsonViewModel) {
        keepMode(old)
        open.clear()
        open += old.open
        cards = old.cards
        picked = old.picked
        fun walk(node: DataNode) { if (node.container) { open += node.path; node.children.forEach(::walk) } }
        old.moreAt.keys.forEach { path ->
            val before = old.find(path) ?: return@forEach
            val last = before.children.lastOrNull() ?: return@forEach
            if (last.path !in old.open) return@forEach
            find(path)?.children?.drop(before.children.size)?.forEach(::walk)
        }
    }

    /** The mode shown is the person's: this model was built before a tap that may have chosen another one (D-400). */
    private fun keepMode(old: JsonViewModel) {
        if (old.mode in modes) mode = old.mode
    }

    /** Takes over what is open and closed in [old], the value read before; an object or list that was not in it keeps this model's default. */
    fun adoptReread(old: JsonViewModel) {
        val before = HashSet<String>()
        fun walk(node: DataNode) { if (node.container) { before += node.path; node.children.forEach(::walk) } }
        old.root?.let(::walk)
        val added = open.filter { it !in before }
        keepMode(old)
        open.clear()
        open += old.open
        open += added
        cards = old.cards
        picked = old.picked
    }

    private fun find(path: String): DataNode? {
        fun walk(n: DataNode): DataNode? = if (n.path == path) n else n.children.firstNotNullOfOrNull(::walk)
        return root?.let(::walk)
    }

    /** The whole value of [node], never the cut preview. */
    fun copyValue(node: DataNode): String = node.copyValue

    fun copyPath(node: DataNode): String = node.path

    // ---- Graph

    /** The cut list a card's row reads on; null for any other row. */
    fun readsOn(row: io.yamsergey.dta.present.network.GraphRow): Any? = if (row.cut) moreAt[row.path]?.takeIf { it.action != null }?.id else null

    private var cards: Set<String>? = null

    private fun shown(): Set<String> = cards ?: (root?.let { GraphLayout.defaultExpanded(it) } ?: emptySet()).also { cards = it }

    fun graph(): DataGraph = GraphLayout.layout(requireNotNull(root) { "not a JSON object or array" }, shown(), measure,
        cut = { node -> moreAt[node.path]?.let { GraphCut(it.text, it.action) } },
        cutRoom = { node -> node.realSize?.let { "$it shown · $it more · Show next ${PagedValue.PAGE}" } })

    private var picked: String? = null

    /** The card the user tapped; dropped when it is no longer in the graph (its parent row was closed). */
    val selectedCard: String? get() = picked?.takeIf { graph().card(it) != null }

    /** Selects a card by its path; null clears. A path that is not a card of the graph selects nothing. */
    fun selectCard(path: String?) {
        picked = path?.takeIf { graph().card(it) != null }
    }

    /** Opens or closes the card below a row (and the cards under it). */
    fun toggleCard(path: String) {
        cards = GraphLayout.toggle(shown(), path)
    }

    /** "+N more" on a card: all its rows. */
    fun showAllRows(path: String) {
        cards = shown() + GraphLayout.moreKey(path)
    }

    /** Every card open, up to the card limit; true when the limit stopped it (the view says so). */
    fun expandAllCards(): Boolean {
        val expansion = GraphLayout.expandAll(root ?: return false)
        cards = expansion.paths
        return expansion.truncated
    }

    /** Every card closed but the root (as the plugin's Collapse all). */
    fun collapseAllCards() {
        cards = emptySet()
    }

    /** The scale and offset that put the whole graph inside a view of the given size, never larger than 1:1. */
    fun fit(viewWidth: Int, viewHeight: Int, margin: Int): Fit {
        val g = graph()
        val scale = minOf((viewWidth - 2f * margin) / g.width, (viewHeight - 2f * margin) / g.height, 1f).coerceAtLeast(MIN_SCALE)
        return Fit(scale, (viewWidth - g.width * scale) / 2f, (viewHeight - g.height * scale) / 2f)
    }

    companion object {
        const val MIN_SCALE = 0.02f
        private const val MARK = "__dta_more_"
    }
}
