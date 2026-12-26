package io.yamsergey.dta.sidecar.ui.network

/** Keeps the row on top of a scrolled list in place when live rows arrive above it. Pure, so it is tested without a device. */
object LiveAnchor {
    class Kept(val index: Int, val added: Int)

    /** Where [firstVisibleId] is in [new], and how many rows above it are not in [old]; null when it is gone. */
    fun keep(old: List<String>, new: List<String>, firstVisibleId: String): Kept? {
        val at = new.indexOf(firstVisibleId)
        if (at < 0) return null
        val known = old.toHashSet()
        var added = 0
        for (i in 0 until at) if (new[i] !in known) added++
        return Kept(at, added)
    }
}

/**
 * Where a list was when another screen covered it (SIDECAR-121). Under it the list is laid out again, taller without
 * the bars, and a ListView scrolled to its end then moves to fill the space: the place is put back when it shows again.
 */
class ListHold {
    class Place(val index: Int, val top: Int)

    private var id: String? = null
    private var top = 0
    private var held = false

    /** The list is covered; [first] is the row on top and [top] its offset. Covered again, the first place stays. */
    fun hide(ids: List<String>, first: Int, top: Int) {
        if (held) return
        held = true
        // A list at its very top stays there by itself, and shows what arrived meanwhile.
        id = if (first > 0 || top < 0) ids.getOrNull(first) else null
        this.top = top
    }

    /** The list shows again: where to put it, or null when it was not held or its row is gone. */
    fun show(ids: List<String>): Place? {
        if (!held) return null
        held = false
        val at = ids.indexOf(id ?: return null)
        return if (at < 0) null else Place(at, top)
    }
}
