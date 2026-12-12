package io.yamsergey.dta.protocol.layout

/** The node with [children] in place of its own. */
fun Node.withChildren(children: List<Node>): Node = when (this) {
    is ViewNode -> copy(children = children)
    is ComposeNode -> copy(children = children)
    is FallbackNode -> copy(children = children)
}

/** The node with its overview statistics set (077 FR-012). */
fun Node.withStats(childCount: Int?, subtreeSize: Int?, childrenOmitted: Boolean?): Node = when (this) {
    is ViewNode -> copy(childCount = childCount, subtreeSize = subtreeSize, childrenOmitted = childrenOmitted)
    is ComposeNode -> copy(childCount = childCount, subtreeSize = subtreeSize, childrenOmitted = childrenOmitted)
    is FallbackNode -> copy(childCount = childCount, subtreeSize = subtreeSize, childrenOmitted = childrenOmitted)
}

/** Every node of the tree, depth first in tree order. */
fun Node.walk(): Sequence<Node> = sequence {
    suspend fun SequenceScope<Node>.go(n: Node) {
        yield(n)
        n.children.forEach { go(it) }
    }
    go(this@walk)
}
