package io.yamsergey.dta.protocol.layout

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 077 R5, FR-014: call chains travel as deltas. A node's `callChain` holds the frames added since the nearest ancestor
 * that has a chain (in the same answer). The rule, on both sides of the wire and for every client (constitution VI):
 *
 *  - no ancestor with a chain in the answer: `callChain` is the full chain and `chainBase` is true;
 *  - the chain extends the ancestor's: `callChain` is what follows it (empty = "same as the ancestor's");
 *  - it does not extend it (a filtered chain can differ): `chainKeep` frames of the ancestor's, then `callChain`.
 *
 * Rebuild: full = ancestor's full[0:chainKeep ?: ancestor.size] + callChain, or `callChain` for a base. A node with no
 * chain has no `callChain` at all (told apart from the empty delta).
 */
object ChainDelta {
    /** How a full chain is written after [ancestor]'s full chain (null = none in the answer). */
    data class Written<F>(val frames: List<F>, val base: Boolean, val keep: Int?)

    fun <F> write(ancestor: List<F>?, full: List<F>): Written<F> {
        if (ancestor == null) return Written(full, true, null)
        var n = 0
        val limit = minOf(ancestor.size, full.size)
        while (n < limit && ancestor[n] == full[n]) n++
        return if (n == ancestor.size) Written(full.drop(n), false, null) else Written(full.drop(n), false, n)
    }

    fun <F> read(ancestor: List<F>?, delta: List<F>, base: Boolean, keep: Int?): List<F> =
        if (base || ancestor == null) delta else ancestor.take(keep ?: ancestor.size) + delta

    /** [root] (full chains) with every chain written as a delta; the first chain on each path from [root] is a base. */
    fun encode(root: Node): Node = encode(root, null)

    /**
     * 077 FR-015: [root] (full chains) with every chain cut to the frames of [packages] (a package or one below it) and marked
     * `chainFiltered`. Only frames that name their package can match; library frames name theirs when the capture asked for
     * framework frames, so a filter that names a library package needs a capture with them.
     */
    fun filter(root: Node, packages: List<String>): Node {
        fun keeps(f: Frame) = f.packageName?.let { p -> packages.any { p == it || p.startsWith("$it.") } } == true
        fun go(n: Node): Node {
            val kids = n.children.map(::go)
            return if (n is ComposeNode && n.callChain != null) n.copy(callChain = n.callChain.filter(::keeps), chainFiltered = true, children = kids) else n.withChildren(kids)
        }
        return go(root)
    }

    /** Full chains for matches, which carry no ancestors: each is its own base. */
    fun asBase(node: Node): Node = if (node is ComposeNode && node.callChain != null) node.copy(chainBase = true, chainKeep = null) else node

    private fun encode(node: Node, ancestor: List<Frame>?): Node {
        val own = (node as? ComposeNode)?.callChain
        val next = own ?: ancestor
        val kids = node.children.map { encode(it, next) }
        val written = if (node is ComposeNode && own != null) {
            val w = write(ancestor, own)
            node.copy(callChain = w.frames, chainBase = w.base.takeIf { it }, chainKeep = w.keep, children = kids)
        } else {
            node.withChildren(kids)
        }
        return written
    }

    /** The inverse of [encode]: [root] with full chains and no `chainBase` / `chainKeep`. Safe on a tree that already has full chains only when none is flagged. */
    fun rebuild(root: Node): Node = rebuild(root, null)

    private fun rebuild(node: Node, ancestor: List<Frame>?): Node {
        val delta = (node as? ComposeNode)?.callChain
        val full = delta?.let { read(ancestor, it, (node as ComposeNode).chainBase == true, node.chainKeep) }
        val next = full ?: ancestor
        val kids = node.children.map { rebuild(it, next) }
        return if (node is ComposeNode && full != null) node.copy(callChain = full, chainBase = null, chainKeep = null, children = kids) else node.withChildren(kids)
    }

    /** [rebuild] over a JSON node (the plugin and the CLI text read answers as JSON). */
    fun rebuild(root: JsonObject): JsonObject = rebuildJson(root, null)

    private fun rebuildJson(node: JsonObject, ancestor: List<JsonElement>?): JsonObject {
        val delta = (node["callChain"] as? JsonArray)?.toList()
        val full = delta?.let {
            read(ancestor, it, (node["chainBase"] as? JsonPrimitive)?.booleanOrNull == true, (node["chainKeep"] as? JsonPrimitive)?.intOrNull)
        }
        val next = full ?: ancestor
        val kids = (node["children"] as? JsonArray)?.map { rebuildJson(it as JsonObject, next) }
        val out = LinkedHashMap<String, JsonElement>(node)
        if (full != null) {
            out["callChain"] = JsonArray(full)
            out.remove("chainBase")
            out.remove("chainKeep")
        }
        if (kids != null) out["children"] = JsonArray(kids)
        return JsonObject(out)
    }
}
