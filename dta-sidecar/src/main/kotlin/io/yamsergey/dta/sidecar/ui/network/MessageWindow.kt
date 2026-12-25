package io.yamsergey.dta.sidecar.ui.network

/**
 * The part of a socket's messages the Messages tab draws: a page around the message in [focus], or the latest page, grown a page at a time by
 * "Earlier" / "Later". A connection keeps up to 1000 messages and each row is several views, so drawing them all took seconds on a phone.
 * [total] and [focus] count from 0 in the chronological list.
 */
class MessageWindow(private val total: Int, focus: Int?, private val size: Int = PAGE) {
    var range: IntRange = IntRange.EMPTY
        private set

    val hiddenBefore: Int get() = if (total == 0) 0 else range.first
    val hiddenAfter: Int get() = if (total == 0) 0 else total - 1 - range.last

    init {
        val take = minOf(size, total)
        val start = when {
            total == 0 -> 0
            focus == null -> total - take
            else -> (focus - take / 2).coerceIn(0, total - take)
        }
        range = start until start + take
    }

    /** The window over a list that gained [added] messages at its start: the same messages stay shown and a page more opens above them. */
    fun loadedBefore(added: Int, newTotal: Int, size: Int = PAGE): MessageWindow =
        MessageWindow(newTotal, focus = null, size = size).also { it.range = (range.first + added)..(range.last + added); it.showEarlier() }

    fun showEarlier() { range = maxOf(0, range.first - size) until range.last + 1 }

    fun showLater() { range = range.first until minOf(total, range.last + 1 + size) }

    companion object {
        const val PAGE = 50
    }
}
