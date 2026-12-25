package io.yamsergey.dta.sidecar.ui.data

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.link.LinkState
import io.yamsergey.dta.sidecar.link.LinkStatus
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * The Data section (feature 081, US4): the stores by kind; a store opens as its keys or its tables, a table as its rows.
 * A small stack of screens inside the section; Back goes up one. Reading and writing run on the session's worker and the
 * views are updated on the main thread; while the app is not running the stores are read from files and nothing can change.
 */
class DataScreen(private val context: Context, private val session: SidecarSession, private val widthDp: Int) {
    private val ui = Ui(context)
    private val model = DataListModel(session.data, session.appLabel)
    private val frame = FrameLayout(context)
    private val stack = ArrayList<Level>()
    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private fun rootView(): View = ScrollView(context).apply { addView(root) }

    /** One level of the stack: its view and how to read it again. */
    private class Level(val title: String, val view: View, val reload: () -> Unit)

    val view: View get() = frame

    /** The count line for the top bar. */
    var subtitleListener: ((String) -> Unit)? = null

    init {
        model.onChange = { session.runOnMain { if (stack.size == 1) renderRoot() } }
        stack += Level("Data", rootView(), ::loadRoot)
        frame.addView(stack[0].view)
        renderRoot()
    }

    fun onShown(status: LinkStatus) {
        if (status.state == LinkState.CONNECTING) return
        stack.last().reload()
    }

    fun onStatus(status: LinkStatus) = onShown(status)

    /** Back goes up one level; false at the top. */
    fun onBack(): Boolean {
        if (stack.size <= 1) return false
        pop()
        return true
    }

    private fun loadRoot() { session.worker.execute { model.load() } }

    private fun renderRoot() {
        val s = model.state
        root.removeAllViews()
        s.note?.let { root.addView(ui.note(it), margins()) }
        s.error?.let { root.addView(ui.label(it, 13f, ui.error).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }) }
        s.notes.forEach { root.addView(ui.note(it), margins()) }
        if (!s.loaded) root.addView(ui.label("Reading…", 14f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16)) })
        s.groups.forEach { g ->
            root.addView(ui.label(g.title, 13f, ui.accent, bold = true).apply { setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(4)) })
            g.none?.let { root.addView(ui.label(it, 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }) }
            g.stores.forEach { store -> root.addView(storeRow(store)) }
        }
        subtitleListener?.invoke(if (s.loaded) "${s.groups.sumOf { it.stores.size }} stores" else "")
    }

    private fun storeRow(store: DataListModel.StoreRow): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
        isClickable = true
        addView(ui.label(store.name, 15f, ui.text, bold = true))
        addView(ui.label(store.subtitle, 12f, ui.muted, mono = true))
        store.why?.let { addView(ui.label(it, 12f, ui.warn)) }
        setOnClickListener { open(store) }
    }

    private fun open(store: DataListModel.StoreRow) {
        when (store.opens) {
            DataListModel.Opens.KEYS -> push(store.name, KeyValueScreen(context, session, store.id).also { it.load() }.view) { }
            DataListModel.Opens.TABLES -> {
                val tables = TablesScreen(context, session, store.id) { table -> push(table, TableScreen(context, session, store.id, table, widthDp).also { it.load() }.view) { } }
                tables.load()
                push(store.name, tables.view) { tables.load() }
            }
            DataListModel.Opens.NOTHING -> {}
        }
    }

    private fun push(title: String, content: View, reload: () -> Unit) {
        val level = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ui.dp(8), ui.dp(6), ui.dp(12), ui.dp(6))
                addView(ui.label("←", 22f, ui.muted).apply { gravity = Gravity.CENTER; contentDescription = "Back"; isClickable = true; setOnClickListener { pop() } }, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
                addView(ui.label(title, 16f, ui.text, bold = true, lines = 1), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
            addView(ui.divider())
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        stack += Level(title, level, reload)
        frame.removeAllViews()
        frame.addView(level)
    }

    private fun pop() {
        stack.removeAt(stack.size - 1)
        frame.removeAllViews()
        frame.addView(stack.last().view)
        if (stack.size == 1) renderRoot()
    }

    private fun margins() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4)) }
}
