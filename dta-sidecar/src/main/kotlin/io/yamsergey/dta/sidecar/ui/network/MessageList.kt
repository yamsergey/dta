package io.yamsergey.dta.sidecar.ui.network

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * A socket's Messages page. A live one is read again every 2 s: its [column] stays, rows are appended and trimmed and a
 * row that left is used for the next that comes, so a read costs what is new and a finger finds every other row where it
 * was. Main thread only.
 */
internal class MessageList(
    private val context: Context,
    private val ui: Ui,
    private val openRows: MutableSet<String>,
    private val margins: () -> LinearLayout.LayoutParams,
    /** "Earlier" or ([later]) "Later" tapped. */
    private val onPage: (later: Boolean) -> Unit,
    /** A message's payload, to show under its row; [forget] when the row no longer shows that message. */
    private val payload: (MessageRow) -> View,
    private val forget: (id: String) -> Unit,
    /** A row was opened or closed: whether any is open now. */
    private val onOpen: (any: Boolean) -> Unit = {},
) {
    private class Item(val block: LinearLayout, val arrow: TextView, val preview: TextView, val time: TextView, val size: TextView, val expanded: LinearLayout) {
        var message: MessageRow? = null
    }

    val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(0, ui.dp(4), 0, ui.dp(16)) }
    private val empty = ui.label("No messages yet.", 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }
    private val note = ui.note("")
    private val earlierUnread = ui.textButton("") { onPage(false) }
    private val earlier = ui.textButton("") { onPage(false) }
    private val later = ui.textButton("") { onPage(true) }
    private val laterUnread = ui.textButton("") { onPage(true) }
    private val ids = ArrayList<String>()
    private val items = ArrayList<Item>()
    private val spare = ArrayList<Item>()
    private val heads: Int

    init {
        column.addView(empty)
        listOf(note, earlierUnread, earlier).forEach { column.addView(it, margins()) }
        heads = column.childCount
        listOf(later, laterUnread).forEach { column.addView(it, margins()) }
    }

    fun update(v: EntryView, window: MessageWindow) {
        empty.shownIf(v.messages.isEmpty())
        val said = v.noteFor(window.range)
        note.text = said.orEmpty()
        note.shownIf(said != null)
        say(earlierUnread, "Earlier messages › (${v.messagesBefore} not loaded)", window.hiddenBefore == 0 && v.messagesBefore > 0)
        say(earlier, "Earlier messages (${window.earlier(v.messagesBefore)})", window.hiddenBefore > 0)
        say(later, "Later messages (${window.later(v.messagesAfter)})", window.hiddenAfter > 0)
        say(laterUnread, "Later messages › (${v.messagesAfter} not loaded)", window.hiddenAfter == 0 && v.messagesAfter > 0)
        val next = v.messages.slice(window.range)
        RowDiff.apply(ids, next.map { it.id }, remove = { at, id ->
            val item = items.removeAt(at)
            column.removeView(item.block)
            forget(id)
            spare += item
        }, add = { at, _ ->
            val item = spare.removeLastOrNull() ?: make()
            items.add(at, item)
            column.addView(item.block, heads + at)
        })
        next.forEachIndexed { i, m -> if (items[i].message != m) bind(items[i], m) }
    }

    private fun View.shownIf(shown: Boolean) { visibility = if (shown) View.VISIBLE else View.GONE }

    private fun say(button: TextView, text: String, shown: Boolean) {
        if (shown && button.text.toString() != text) button.text = text
        button.shownIf(shown)
    }

    private fun bind(item: Item, m: MessageRow) {
        item.message = m
        item.block.tag = m.id
        item.arrow.text = m.arrow
        item.arrow.setTextColor(if (m.arrow == "↑") ui.accent else ui.socket)
        item.preview.text = m.preview
        item.time.text = m.time
        item.size.text = m.size
        item.expanded.removeAllViews()
        item.expanded.visibility = View.GONE
        if (m.id in openRows) open(item)
    }

    private fun open(item: Item) {
        val m = item.message ?: return
        if (item.expanded.childCount == 0) item.expanded.addView(payload(m), margins())
        item.expanded.visibility = View.VISIBLE
    }

    private fun make(): Item {
        val arrow = ui.label("", 14f, ui.socket, bold = true)
        val preview = ui.label("", 12.5f, ui.text, mono = true, lines = 2)
        val time = ui.label("", 11f, ui.muted).apply { gravity = Gravity.END }
        val size = ui.label("", 11f, ui.muted).apply { gravity = Gravity.END }
        val expanded = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val block = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val item = Item(block, arrow, preview, time, size, expanded)
        block.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6))
            isClickable = true
            addView(arrow, LinearLayout.LayoutParams(ui.dp(24), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(preview, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(time)
                addView(size)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = ui.dp(8) })
            setOnClickListener {
                val id = item.message?.id ?: return@setOnClickListener
                if (expanded.visibility == View.VISIBLE) { expanded.visibility = View.GONE; openRows -= id }
                else { openRows += id; open(item) }
                onOpen(items.any { it.expanded.visibility == View.VISIBLE })
            }
        }, ui.matchWidth())
        block.addView(expanded, ui.matchWidth())
        return item
    }
}
