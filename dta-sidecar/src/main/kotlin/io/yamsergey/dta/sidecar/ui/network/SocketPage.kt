package io.yamsergey.dta.sidecar.ui.network

/**
 * A socket as the Messages tab shows it: what was read ([view]) and the part of it drawn ([window]), with what each of
 * the two kinds of read does to them: the one a tap asks for and the periodic one of a live socket. Main thread only.
 */
class SocketPage(view: EntryView, window: MessageWindow = MessageWindow(view.messages.size, null)) {
    var view: EntryView = view
        private set
    var window: MessageWindow = window
        private set
    /** A tap's read is running. */
    private var reading = false

    enum class Step { DRAWN, READ, NONE }

    /** One tap on "Earlier" / "Later": a page more of what is read is drawn, or a read is needed for it. */
    fun step(later: Boolean): Step = when {
        !later && window.hiddenBefore > 0 -> Step.DRAWN.also { window.showEarlier() }
        later && window.hiddenAfter > 0 -> Step.DRAWN.also { window.showLater() }
        (if (later) view.messagesAfter else view.messagesBefore) > 0 -> Step.READ.also { reading = true }
        else -> Step.NONE
    }

    /** The tap's read: the messages drawn stay and a page more opens on its side. */
    fun wider(read: EntryView, later: Boolean) {
        reading = false
        window = window.reloaded(view.messages.map { it.id }, read.messages.map { it.id }, earlier = !later)
        view = read
    }

    fun failed() { reading = false }

    /** Where the periodic read is to be made: null for the latest, else the middle of what is drawn. */
    fun readAround(): String? =
        if (view.messagesAfter > 0 || window.hiddenAfter > 0) view.messages.getOrNull((window.range.first + window.range.last) / 2)?.id else null

    /**
     * The periodic read, begun when [base] was shown: false when it is not taken, because what it read over is no longer
     * shown or a tap's read, which replaces it, is running (D-400). Read back in history the same messages stay drawn; at
     * the latest, the new ones join them.
     */
    fun reread(base: EntryView, fresh: EntryView): Boolean {
        if (base !== view || reading) return false
        val drawn = window.range.count()
        val back = window.takeIf { view.messagesAfter > 0 || it.hiddenAfter > 0 }?.reloaded(view.messages.map { it.id }, fresh.messages.map { it.id }, earlier = null)
        view = fresh
        window = back ?: MessageWindow(fresh.messages.size, null, maxOf(MessageWindow.PAGE, drawn))
        return true
    }
}
