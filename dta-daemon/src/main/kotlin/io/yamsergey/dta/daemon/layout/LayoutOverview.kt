package io.yamsergey.dta.daemon.layout

import io.yamsergey.dta.protocol.answers.Omitted
import io.yamsergey.dta.protocol.answers.Syntax
import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.layout.ChainDelta
import io.yamsergey.dta.protocol.layout.ComposeNode
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.Node
import io.yamsergey.dta.protocol.layout.Window
import io.yamsergey.dta.protocol.layout.walk
import io.yamsergey.dta.protocol.layout.withChildren
import io.yamsergey.dta.protocol.layout.withStats
import io.yamsergey.dta.protocol.rpc.DtaJson
import java.util.IdentityHashMap

/**
 * 077 R4: a client's capture (full chains) read as an overview, an opening of one node, or whole. Every answer carries the
 * chains as deltas (R5) with a base on the first chain of each returned subtree, and parameters in full wherever a call's
 * owner is not in the answer. What an overview or opening leaves out is stated as `omitted` with the id that opens it.
 * Pure: no device, no clock.
 */
object LayoutOverview {
    /** Half of the agent server's default bound (R4); the same for the command line's text. */
    const val BUDGET = io.yamsergey.dta.protocol.answers.AnswerFit.BUDGET

    /** The rest of the answer around the tree (the selection statement, the screen, the capture's statements). */
    private const val ENVELOPE = 1024

    /** An opening or overview that names its depth is held to the bound, not to half of it. */
    const val OPEN_BUDGET = io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET

    /** How deep an opening goes without `depth`. */
    const val OPEN_DEPTH = 3

    /** Levels an overview may go down: the deepest the library keeps. */
    const val MAX_DEPTH = 64

    /** The whole tree, nothing left out; chains as deltas, filtered when [packages] are named. */
    fun whole(capture: LayoutCapture, packages: List<String>?): LayoutCapture {
        val filtered = filtered(capture, packages)
        return filtered.copy(windows = filtered.windows.map { it.copy(root = ChainDelta.encode(it.root)) })
    }

    /** The first levels of every window that fit [BUDGET] (or [depth] levels below the roots, held to [OPEN_BUDGET]). */
    fun overview(capture: LayoutCapture, depth: Int?, packages: List<String>?, syntax: Syntax = Syntax.MCP): LayoutCapture {
        val full = filtered(capture, packages)
        val sizes = Sizes(full.windows.map { it.root })
        return fit(full, depth ?: MAX_DEPTH, if (depth == null) BUDGET else OPEN_BUDGET, syntax) { levels ->
            val omitted = ArrayList<OmittedItem>()
            Cut(full.windows.map { it.copy(root = cut(it.root, levels, sizes, omitted)) }, omitted)
        }
    }

    /** The subtree under [id] to [depth] levels (default [OPEN_DEPTH], fitted to [BUDGET]); null when the capture holds no such node. */
    fun open(capture: LayoutCapture, id: Long, depth: Int?, packages: List<String>?, syntax: Syntax = Syntax.MCP): LayoutCapture? {
        val full = filtered(capture, packages)
        val (window, node) = full.windows.firstNotNullOfOrNull { w -> w.root.walk().firstOrNull { it.id == id }?.let { w to it } } ?: return null
        val sizes = Sizes(listOf(node))
        return fit(full, depth ?: OPEN_DEPTH, if (depth == null) BUDGET else OPEN_BUDGET, syntax) { levels ->
            val omitted = ArrayList<OmittedItem>()
            Cut(listOf(window.copy(root = cut(node, levels, sizes, omitted))), omitted)
        }
    }

    /** The windows cut at some level; [omitted] says what lies below the cut. */
    private class Cut(val windows: List<Window>, val omitted: List<OmittedItem>)

    /**
     * The deepest cut, from one level up to [maxDepth], whose answer fits [budget]; one level is shown even when it does not
     * fit (an answer must make progress). A tree that is shown whole needs no deeper cut.
     */
    private fun fit(full: LayoutCapture, maxDepth: Int, budget: Int, syntax: Syntax, cutAt: (Int) -> Cut): LayoutCapture {
        val owners = owners(full.windows.map { it.root })
        var best: LayoutCapture? = null
        var levels = minOf(1, maxDepth)
        while (levels <= maxDepth) {
            val candidate = cutAt(levels)
            val answer = finish(full, candidate, owners, syntax)
            if (best != null && size(answer) + ENVELOPE > budget) break
            best = answer
            if (candidate.omitted.isEmpty()) break
            levels++
        }
        return best!!
    }

    /** The answer for [cut]: chains as deltas, the parameters of calls whose owner is not in it, and the statement. */
    private fun finish(full: LayoutCapture, cut: Cut, owners: Map<Long, ComposeNode>, syntax: Syntax): LayoutCapture {
        val present = cut.windows.flatMap { it.root.walk().toList() }.mapNotNull { it.id }.toSet()
        fun inline(n: Node): Node {
            val kids = n.children.map(::inline)
            val owner = (n as? ComposeNode)?.sameCallAs?.takeIf { it !in present }?.let(owners::get)
            return if (n is ComposeNode && owner != null) n.copy(parameters = owner.parameters, defaultParameters = owner.defaultParameters, sameCallAs = null, children = kids) else n.withChildren(kids)
        }
        val statement = Omitted.of(cut.omitted, syntax)
        return full.copy(
            windows = cut.windows.map { it.copy(root = ChainDelta.encode(inline(it.root))) },
            omitted = statement?.omitted,
            how = statement?.how,
        )
    }

    private fun cut(node: Node, levels: Int, sizes: Sizes, omitted: MutableList<OmittedItem>): Node {
        val size = sizes.of(node)
        if (levels == 0 && node.children.isNotEmpty()) {
            node.id?.let { omitted += OmittedItem.children(it, size - 1) }
            return node.withChildren(emptyList()).withStats(node.children.size, size, true)
        }
        return node.withChildren(node.children.map { cut(it, levels - 1, sizes, omitted) }).withStats(node.children.size, size, null)
    }

    private fun owners(roots: List<Node>): Map<Long, ComposeNode> {
        val out = HashMap<Long, ComposeNode>()
        roots.forEach { r -> r.walk().filterIsInstance<ComposeNode>().forEach { n -> n.id?.let { out.putIfAbsent(it, n) } } }
        return out
    }

    private fun size(answer: LayoutCapture) = DtaJson.encodeToString(LayoutCapture.serializer(), answer).toByteArray().size

    /** A filtered capture's answer: each match holds its full chain as its own base (it has no ancestors in the answer), cut to [packages] when named. */
    fun matched(capture: LayoutCapture, packages: List<String>?): LayoutCapture {
        val f = filtered(capture, packages)
        return f.copy(matches = f.matches?.map { m -> m.copy(node = ChainDelta.asBase(m.node)) })
    }

    /**
     * D-268 (077 FR-008, constitution X): the leading matches that fit [budget], with `omitted` (items, `matches`) and a `how` naming
     * the filter parameters that narrow it and `output`; unchanged when they all fit. At least one match is kept.
     */
    fun fitMatches(capture: LayoutCapture, budget: Int = BUDGET, syntax: Syntax = Syntax.MCP): LayoutCapture {
        val all = capture.matches ?: return capture
        fun with(n: Int) = capture.copy(matches = all.take(n))
        if (size(capture) + ENVELOPE <= budget) return capture
        var lo = 1
        var hi = all.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (size(with(mid)) + ENVELOPE <= budget) lo = mid else hi = mid - 1
        }
        val left = all.size - lo
        val how = "${syntax.op("layout.tree")} left out $left of ${all.size} matches (the first $lo are shown): narrow the filter (text, type, resourceId or rootId), or give ${syntax.file} for every match"
        return with(lo).copy(omitted = (capture.omitted.orEmpty()) + OmittedItem.items(left, null, "matches"), how = listOfNotNull(capture.how, how).joinToString("; "))
    }

    /** Chains cut to [packages] (and marked), or as they are. */
    private fun filtered(capture: LayoutCapture, packages: List<String>?): LayoutCapture =
        if (packages.isNullOrEmpty()) capture else capture.copy(
            windows = capture.windows.map { it.copy(root = ChainDelta.filter(it.root, packages)) },
            matches = capture.matches?.map { m -> m.copy(node = ChainDelta.filter(m.node, packages)) },
        )

    /** Nodes in each subtree, itself included. */
    private class Sizes(roots: List<Node>) {
        private val sizes = IdentityHashMap<Node, Int>()
        init { roots.forEach(::count) }
        private fun count(n: Node): Int = sizes.getOrPut(n) { 1 + n.children.sumOf(::count) }
        fun of(n: Node): Int = sizes[n] ?: count(n)
    }
}
