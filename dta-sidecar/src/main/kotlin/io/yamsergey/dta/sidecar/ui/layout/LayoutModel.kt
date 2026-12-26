package io.yamsergey.dta.sidecar.ui.layout

import io.yamsergey.dta.protocol.layout.ComposeNode
import io.yamsergey.dta.protocol.layout.Interaction
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.Node
import io.yamsergey.dta.protocol.layout.Rect
import io.yamsergey.dta.protocol.layout.ScreenImageState
import io.yamsergey.dta.protocol.layout.ViewNode
import io.yamsergey.dta.protocol.layout.Visibility

/** Says that captures over the [kept] limit are gone (data model: "last 5 kept, older deleted, stated"); null when none are. */
internal fun olderCapturesNote(deleted: Int, kept: Int = 5): String? = if (deleted <= 0) null else
    "The last $kept captures are kept: $deleted older ${if (deleted == 1) "one was" else "ones were"} deleted."

/**
 * The Layout screen's state (feature 081, US6): the capture's windows as one flat list of rows (open and close nodes), the chosen
 * node, and the link between the tree and the screenshot through the nodes' bounds: a row's bounds are drawn on the picture, a
 * touch on the picture chooses the deepest node under it. Pure Kotlin; the views only draw it.
 */
class LayoutModel(val capture: LayoutCapture) {
    /** A rectangle in picture pixels. */
    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float)

    class Row(val index: Int, val depth: Int, val node: Node, val name: String, val hint: String, val expandable: Boolean, val expanded: Boolean)

    private class Item(val node: Node, val depth: Int, val parent: Int, val window: Int, val name: String)

    private val items = ArrayList<Item>()
    private val opened = HashSet<Int>()
    private var selectedIndex = -1

    private val image = capture.screenImage?.takeIf { it.state == ScreenImageState.PRESENT }
    val hasImage: Boolean get() = image != null

    /** Why there is no picture ("a secure window is on screen"); null when there is one or nothing was asked for. */
    val imageNote: String? = capture.screenImage?.takeIf { it.state != ScreenImageState.PRESENT }?.let { it.reason ?: it.state.name.lowercase() }

    /** Said under the picture: what it holds and what it cannot (the app reads its own windows, nothing of the system's). */
    val pictureNote: String? = if (image != null) "The picture holds the app's own windows. The notification shade, system dialogs and other apps are not in it." else null

    /** What the capture could not give, in words (the sidekick's degradation markers), for the screen to state. */
    val notes: List<String> = capture.degraded.orEmpty()
        .filterNot { marker -> imageNote != null && imageNote in marker.reason } // why there is no picture is said once, under it
        .map { noteOf(it.reason) }.distinct()

    init {
        capture.windows.forEachIndexed { w, window -> add(window.root, 0, -1, w) }
        items.forEachIndexed { i, item -> if (item.depth < OPEN_DEPTH && item.node.children.isNotEmpty()) opened += i }
    }

    private fun add(node: Node, depth: Int, parent: Int, window: Int) {
        val index = items.size
        items += Item(node, depth, parent, window, nameOf(node))
        node.children.forEach { add(it, depth + 1, index, window) }
    }

    /** The chosen node and the open rows, by their place in the capture, for a model built again from the same capture. */
    class State(val selected: Int, val opened: Set<Int>)

    fun state(): State = State(selectedIndex, opened.toSet())

    fun restore(state: State) {
        selectedIndex = state.selected
        opened.clear()
        opened += state.opened
    }

    /** The rows now on the list: a closed node hides its subtree. */
    val rows: List<Row>
        get() {
            val out = ArrayList<Row>()
            var hiddenBelow = Int.MAX_VALUE
            items.forEachIndexed { i, item ->
                if (item.depth > hiddenBelow) return@forEachIndexed
                hiddenBelow = Int.MAX_VALUE
                val expandable = item.node.children.isNotEmpty()
                val open = i in opened
                out += Row(i, item.depth, item.node, item.name, hintOf(item.node), expandable, open)
                if (expandable && !open) hiddenBelow = item.depth
            }
            return out
        }

    fun toggle(rowIndex: Int) {
        val row = rows.getOrNull(rowIndex) ?: return
        if (!row.expandable) return
        if (!opened.remove(row.index)) opened += row.index
    }

    fun expandAll() { items.forEachIndexed { i, item -> if (item.node.children.isNotEmpty()) opened += i } }

    fun collapseAll() { opened.clear() }

    fun selectRow(rowIndex: Int) { rows.getOrNull(rowIndex)?.let { selectedIndex = it.index } }

    val selected: Node? get() = items.getOrNull(selectedIndex)?.node

    /** The list position of the chosen node, null when it is not among the rows. */
    val selectedRow: Row? get() = rows.firstOrNull { it.index == selectedIndex }

    /** The deepest visible node at a point of the picture (the topmost window first, later siblings above earlier ones). Nothing there: unchanged. */
    fun selectAt(x: Float, y: Float) {
        val a = image?.alignment
        val scale = (a?.scale ?: 1f).takeIf { it > 0f } ?: 1f
        val bx = x / scale - (a?.dx ?: 0)
        val by = y / scale - (a?.dy ?: 0)
        val windows = capture.windows.indices.sortedByDescending { capture.windows[it].zOrder }
        for (w in windows) {
            val hit = hit(items.indexOfFirst { it.window == w && it.depth == 0 }, bx, by)
            if (hit >= 0) {
                selectedIndex = hit
                var p = items[hit].parent
                while (p >= 0) { opened += p; p = items[p].parent }
                return
            }
        }
    }

    private fun hit(index: Int, x: Float, y: Float): Int {
        if (index < 0) return -1
        val item = items[index]
        if (!visible(item.node) || !contains(item.node.bounds, x, y)) return -1
        val children = ArrayList<Int>()
        var i = index + 1
        while (i < items.size && items[i].depth > item.depth) { if (items[i].parent == index) children += i; i++ }
        for (c in children.asReversed()) hit(c, x, y).let { if (it >= 0) return it }
        return index
    }

    private fun contains(r: Rect, x: Float, y: Float) = r.width > 0 && r.height > 0 && x >= r.left && x < r.right && y >= r.top && y < r.bottom

    private fun visible(n: Node): Boolean = when (n) {
        is ViewNode -> n.visibility == Visibility.VISIBLE
        is ComposeNode -> n.visible != false
        else -> true
    }

    /** The chosen node's bounds in picture pixels; null without a picture or a choice. */
    val highlight: Box?
        get() {
            val n = selected ?: return null
            val img = image ?: return null
            val a = img.alignment
            val s = a?.scale ?: 1f
            val dx = a?.dx ?: 0
            val dy = a?.dy ?: 0
            val b = n.bounds
            return Box((b.left + dx) * s, (b.top + dy) * s, (b.right + dx) * s, (b.bottom + dy) * s)
        }

    val detailsTitle: String get() = items.getOrNull(selectedIndex)?.name.orEmpty()

    val detailsSubtitle: String
        get() {
            val item = items.getOrNull(selectedIndex) ?: return ""
            return when (val n = item.node) {
                is ComposeNode -> {
                    val place = if (n.sourceFile != null && n.lineNumber != null) "${n.sourceFile}:${n.lineNumber}" else "no source info"
                    val parent = item.parent.takeIf { it >= 0 }?.let { items[it].name }
                    if (parent != null) "$place · in $parent" else place
                }
                is ViewNode -> listOfNotNull(n.className, n.resourceId).joinToString(" · ")
                else -> ""
            }
        }

    /** Label and value pairs of the chosen node: text, bounds, size in dp, clickable, semantics, the place in the code. */
    val details: List<Pair<String, String>>
        get() {
            val n = selected ?: return emptyList()
            val density = capture.screen.density.takeIf { it > 0f } ?: 1f
            val out = ArrayList<Pair<String, String>>()
            n.text?.takeIf { it.isNotEmpty() }?.let { out += "text" to it }
            val b = n.bounds
            out += "bounds" to "${b.left}, ${b.top} – ${b.right}, ${b.bottom} px"
            out += "size" to "${dp(b.width / density)} × ${dp(b.height / density)} dp"
            out += "clickable" to if (Interaction.CLICKABLE in n.interactions || Interaction.LONG_CLICKABLE in n.interactions) "yes" else "no"
            if (!n.enabled) out += "enabled" to "no"
            when (n) {
                is ComposeNode -> {
                    val parts = ArrayList<String>()
                    n.role?.let { r -> parts += r + (n.contentDescription?.let { " \"$it\"" } ?: "") } ?: n.contentDescription?.let { parts += "\"$it\"" }
                    n.testTag?.let { parts += "tag \"$it\"" }
                    if (parts.isNotEmpty()) out += "semantics" to parts.joinToString(" · ")
                    out += "code" to if (n.sourceFile != null && n.lineNumber != null) "${n.sourceFile}:${n.lineNumber}" else "not available (the app gave no source info)"
                }
                is ViewNode -> {
                    n.contentDescription?.let { out += "description" to it }
                    out += "code" to "Views have no place in the code; Compose nodes show File.kt:line"
                }
                else -> {}
            }
            return out
        }

    private fun dp(v: Float): String = if (v == Math.rint(v.toDouble()).toFloat()) v.toInt().toString() else "%.1f".format(v)

    private fun nameOf(n: Node): String = when (n) {
        is ComposeNode -> n.name ?: n.role ?: "Compose"
        is ViewNode -> n.className.substringAfterLast('.')
        else -> "Node"
    }

    private fun hintOf(n: Node): String {
        n.text?.takeIf { it.isNotEmpty() }?.let { return "\"$it\"" }
        n.contentDescription?.takeIf { it.isNotEmpty() }?.let { return "\"$it\"" }
        return when (n) {
            is ViewNode -> n.resourceId?.substringAfterLast('/') ?: ""
            is ComposeNode -> n.testTag?.let { "tag $it" } ?: ""
            else -> ""
        }
    }

    private fun noteOf(code: String): String = when (code) {
        "compose-tooling-absent" -> "Composable names and code places are missing: the app needs androidx.compose.ui:ui-tooling-data (a debug dependency)."
        "compose-source-info-missing" -> "Code places are missing: the app was built without Compose source information."
        "screen-blocked" -> "A secure window is on screen: no picture was taken."
        else -> code.replace('-', ' ')
    }

    private companion object {
        const val OPEN_DEPTH = 3
    }
}
