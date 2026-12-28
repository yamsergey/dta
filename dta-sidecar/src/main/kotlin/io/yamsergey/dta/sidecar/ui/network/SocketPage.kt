package io.yamsergey.dta.sidecar.ui.network

/**
 * A socket as the Messages tab shows it: what was read ([view]) and the part of it drawn ([window]), with what each of
 * the two kinds of read does to them: the one a tap asks for and the periodic one of a live socket. Main thread only.
 */
class SocketPage(view: EntryView, window: MessageWindow = MessageWindow(view.messages.size, null), following: Boolean = true, held: Boolean = false) {
    var view: EntryView = view
        private set
    var window: MessageWindow = window
        private set
    /**
     * Whether the drawn messages follow the newest. "Earlier" stops that, so that what a person went back to stays and they
     * can go on; "Later" all the way to the newest starts it again (D-410).
     */
    var following: Boolean = following
        private set
    /** Following stopped because a message row is open: closing it starts it again (D-425). */
    var held: Boolean = held
        private set
    /** The rows were closed: the next read is of the newest again. */
    private var toNewest = false
    /** A tap's read is running. */
    private var reading = false

    enum class Step { DRAWN, READ, NONE }

    /**
     * One tap on "Earlier" / "Later": a whole page more of what is loaded is drawn, or a read is needed for it (also when less
     * than a page is loaded and there is more to read, so that a tap moves a page).
     */
    fun step(later: Boolean): Step {
        val loaded = if (later) window.hiddenAfter else window.hiddenBefore
        val unread = if (later) view.messagesAfter else view.messagesBefore
        val step = when {
            loaded >= MessageWindow.PAGE || loaded > 0 && unread == 0 -> Step.DRAWN
            unread > 0 -> Step.READ
            else -> Step.NONE
        }
        if (step != Step.NONE) { toNewest = false; if (!later) { following = false; held = false } }
        when (step) {
            Step.DRAWN -> { if (later) window.showLater() else window.showEarlier(); if (later) reached() }
            Step.READ -> reading = true
            Step.NONE -> {}
        }
        return step
    }

    private fun reached() { if (view.messagesAfter == 0 && window.hiddenAfter == 0) following = true }

    /** The tap's read: the messages drawn stay and a page more opens on its side. */
    fun wider(read: EntryView, later: Boolean) {
        reading = false
        window = window.reloaded(view.messages.map { it.id }, read.messages.map { it.id }, earlier = !later)
        view = read
        if (later) reached()
    }

    /** A message row was opened: what is drawn stays while it is read, however fast the socket writes (D-425). */
    fun hold() {
        toNewest = false
        if (following) { following = false; held = true }
    }

    /** No message row is open any more. */
    fun release() {
        if (!held) return
        held = false
        following = true
        toNewest = true
    }

    fun failed() { reading = false }

    /** Where the periodic read is to be made: null for the latest, else the middle of what is drawn. */
    fun readAround(): String? =
        if (toNewest) "end" else if (!following || view.messagesAfter > 0 || window.hiddenAfter > 0) view.messages.getOrNull((window.range.first + window.range.last) / 2)?.id else null

    /**
     * The periodic read, begun when [base] was shown: false when it is not taken, because what it read over is no longer
     * shown or a tap's read, which replaces it, is running (D-400). Read back in history the same messages stay drawn; at
     * the latest, the new ones join them.
     */
    fun reread(base: EntryView, fresh: EntryView): Boolean {
        if (base !== view || reading) return false
        val drawn = window.range.count()
        // A read asked before the row was opened may hold nothing of what is held.
        if (held) view.messages.getOrNull((window.range.first + window.range.last) / 2)?.let { middle -> if (fresh.messages.none { it.id == middle.id }) return false }
        val newest = toNewest && fresh.messagesAfter == 0
        if (newest) toNewest = false
        val back = window.takeIf { !newest && (!following || view.messagesAfter > 0 || it.hiddenAfter > 0) }?.reloaded(view.messages.map { it.id }, fresh.messages.map { it.id }, earlier = null)
        view = fresh
        window = back ?: MessageWindow(fresh.messages.size, null, drawn.coerceIn(MessageWindow.PAGE, MessageWindow.MOST))
        return true
    }
}
