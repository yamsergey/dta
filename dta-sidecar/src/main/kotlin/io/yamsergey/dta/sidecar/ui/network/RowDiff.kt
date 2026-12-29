package io.yamsergey.dta.sidecar.ui.network

/** What it takes to make rows on screen the rows wanted: those gone are taken out, the new ones put in, the rest stay. */
object RowDiff {
    /** [shown] becomes [next]; both keep the order rows have among themselves. [remove] is told of every gone row before [add] of a new one. */
    fun <K> apply(shown: MutableList<K>, next: List<K>, remove: (at: Int, key: K) -> Unit, add: (at: Int, key: K) -> Unit) {
        val wanted = next.toHashSet()
        for (i in shown.indices.reversed()) if (shown[i] !in wanted) remove(i, shown.removeAt(i))
        next.forEachIndexed { i, key -> if (i >= shown.size || shown[i] != key) { shown.add(i, key); add(i, key) } }
        while (shown.size > next.size) remove(shown.lastIndex, shown.removeAt(shown.lastIndex))
    }
}
