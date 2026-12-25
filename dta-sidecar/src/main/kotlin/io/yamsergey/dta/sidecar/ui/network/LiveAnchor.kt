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
