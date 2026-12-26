package io.yamsergey.dta.sidecar.ui.json

import io.yamsergey.dta.present.data.ValueSummary
import io.yamsergey.dta.present.network.DataGraph
import io.yamsergey.dta.present.network.DataNode
import io.yamsergey.dta.present.network.DataTrees
import io.yamsergey.dta.present.network.GraphLayout
import io.yamsergey.dta.present.network.NodeKind
import io.yamsergey.dta.present.network.PrettyJson
import io.yamsergey.dta.sidecar.settings.JsonMode
import io.yamsergey.dta.sidecar.settings.SidecarSettings
import kotlinx.serialization.json.Json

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
) {
    /** The value as a tree; null when [text] is not an object or an array. */
    val root: DataNode? = (DataTrees.json(text) ?: DataTrees.jsonLines(text))?.let(::labelled)

    private fun labelled(node: DataNode): DataNode {
        if (labels.isEmpty()) return node
        val label = labels[node.path]
        return if (label != null) DataNode(node.key, NodeKind.ELEMENT, label, emptyList(), node.path, node.copyValue)
        else DataNode(node.key, node.kind, node.value, node.children.map(::labelled), node.path, node.copyValue)
    }

    private val totalOf: Map<String, Int> = totals.mapNotNull { (segments, total) ->
        segments.fold(root) { at, segment ->
            if (at?.kind == NodeKind.ARRAY) segment.toIntOrNull()?.let { at.children.getOrNull(it) } else at?.children?.firstOrNull { it.key == segment }
        }?.let { it.path to total }
    }.toMap()

    /** The Tree row's text. */
    fun summary(node: DataNode): String =
        if (!summaries || node.path == "$" || (node.kind != NodeKind.OBJECT && node.kind != NodeKind.ARRAY)) node.summary
        else ValueSummary.of(Json.parseToJsonElement(node.copyValue), realSize = totalOf[node.path])

    val modes: List<JsonMode> = if (root == null) listOf(JsonMode.FORMATTED) else JsonMode.entries

    var mode: JsonMode = settings?.jsonMode?.takeIf { it in modes } ?: JsonMode.FORMATTED
        private set

    /** The text indented; as it came when it does not parse. */
    val formatted: String by lazy { PrettyJson.format(text) ?: text }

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

    /** One visible row of the tree. */
    data class TreeRow(val node: DataNode, val depth: Int, val expanded: Boolean)

    private val open = LinkedHashSet<String>().also { s -> root?.let { s += it.path } }

    fun treeRows(): List<TreeRow> {
        val top = root ?: return emptyList()
        val rows = ArrayList<TreeRow>()
        fun walk(node: DataNode, depth: Int) {
            val expanded = node.path in open
            rows += TreeRow(node, depth, expanded)
            if (expanded) node.children.forEach { walk(it, depth + 1) }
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

    /** The whole value of [node], never the cut preview. */
    fun copyValue(node: DataNode): String = node.copyValue

    fun copyPath(node: DataNode): String = node.path

    // ---- Graph

    private var cards: Set<String>? = null

    private fun shown(): Set<String> = cards ?: (root?.let { GraphLayout.defaultExpanded(it) } ?: emptySet()).also { cards = it }

    fun graph(): DataGraph = GraphLayout.layout(requireNotNull(root) { "not a JSON object or array" }, shown(), measure)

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
    }
}
