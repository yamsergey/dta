package io.yamsergey.dta.sidecar.ui.network

/**
 * The part of a socket's messages the Messages tab draws: a page around the message in [focus], or the latest page, grown a page at a time by
 * "Earlier" / "Later". A connection keeps up to 1000 messages and each row is several views, so drawing them all took seconds on a phone.
 * At most [MOST] are drawn: going on one way lets the other end go, and a tap that way brings it back.
 * [total] and [focus] count from 0 in the chronological list.
 */
class MessageWindow(private val total: Int, focus: Int?, private val size: Int = PAGE) {
    var range: IntRange = IntRange.EMPTY
        private set

    val hiddenBefore: Int get() = if (total == 0) 0 else range.first
    val hiddenAfter: Int get() = if (total == 0) 0 else total - 1 - range.last

    /** How many messages are earlier than the drawn ones, of which [unread] are not loaded. */
    fun earlier(unread: Int): Int = hiddenBefore + unread

    /** How many are later than the drawn ones, of which [unread] are not loaded. */
    fun later(unread: Int): Int = hiddenAfter + unread

    init {
        val take = minOf(size, total)
        val start = when {
            total == 0 -> 0
            focus == null -> total - take
            else -> (focus - take / 2).coerceIn(0, total - take)
        }
        range = start until start + take
    }

    /**
     * The window over another read of the connection (the app answers 1000 messages at most, so reading on drops messages at
     * the other end): the messages that are still there stay shown, and a page more opens above them ([earlier]) or below
     * (false); null: the same window read again, no page more.
     */
    fun reloaded(old: List<String>, new: List<String>, earlier: Boolean?): MessageWindow {
        // A message both reads have: the edge the read was made around.
        val anchor = when (earlier) { true -> 0; false -> old.lastIndex; null -> (range.first + range.last) / 2 }
        val at = new.indexOf(old.getOrNull(anchor))
        // A read with none of them: its latest, as many as were drawn.
        if (at < 0 || range.isEmpty()) return MessageWindow(new.size, null, maxOf(size, range.count()))
        val shift = at - anchor
        return MessageWindow(new.size, null).also {
            it.range = (range.first + shift).coerceIn(0, new.lastIndex)..(range.last + shift).coerceIn(0, new.lastIndex)
            when (earlier) { true -> it.showEarlier(); false -> it.showLater(); null -> {} }
        }
    }

    /** The window as it was kept, within this list. */
    fun at(kept: IntRange): MessageWindow = also { if (kept.first in 0 until total) range = kept.first..minOf(kept.last, total - 1) }

    fun showEarlier() {
        val from = maxOf(0, range.first - size)
        range = from until minOf(range.last + 1, from + MOST)
    }

    fun showLater() {
        val to = minOf(total, range.last + 1 + size)
        range = maxOf(range.first, to - MOST) until to
    }

    companion object {
        const val PAGE = 50
        /**
         * Well under the 1000 a read answers: the periodic read, made around the drawn messages, then leaves loaded ones on
         * both sides. Drawn close to 1000, each read halved what was left above and "Earlier" all but stopped (D-410).
         */
        const val MOST = 400
    }
}
