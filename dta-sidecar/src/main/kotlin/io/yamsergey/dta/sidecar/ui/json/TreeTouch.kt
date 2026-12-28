package io.yamsergey.dta.sidecar.ui.json

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.ListView

/**
 * Who owns a swipe on the tree when it sits in a page or a sheet that scrolls: the tree, when it has rows that way; else
 * what is around it. Said once a gesture, so a swipe that scrolls the tree to its end does not go on into the page (or pull
 * a sheet down). [more] answers whether the tree can scroll down (1) or up (-1). Pure, so it is tested without a device.
 */
object TreeTouch {
    /** On touch down, before the direction is known. */
    fun claim(more: (direction: Int) -> Boolean): Boolean = more(1) || more(-1)

    /** Once the finger has moved by [dy] (negative: up). */
    fun keep(dy: Float, more: (direction: Int) -> Boolean): Boolean = more(if (dy < 0) 1 else -1)
}

/**
 * The tree's list. Its rows take the touches, so the list is asked where every touch passes it on the way to them
 * ([dispatchTouchEvent]), not by a listener of its own.
 */
internal class TreeListView(context: Context) : ListView(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downY = 0f
    private var kept: Boolean? = null

    /** Lays the rows out as soon as they change: until the next frame a press finds none (D-400). */
    fun settle() { if (isLaidOut) layoutChildren() }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downY = event.rawY
            kept = null
            parent?.requestDisallowInterceptTouchEvent(TreeTouch.claim(::canScrollList))
        }
        val dy = event.rawY - downY
        if (kept == null && event.actionMasked == MotionEvent.ACTION_MOVE && Math.abs(dy) > slop) kept = TreeTouch.keep(dy, ::canScrollList)
        val handled = super.dispatchTouchEvent(event)
        // After the list's own handling, which claims the gesture as soon as it starts to scroll, at an end too.
        if (event.actionMasked == MotionEvent.ACTION_MOVE) kept?.let { parent?.requestDisallowInterceptTouchEvent(it) }
        return handled
    }
}
