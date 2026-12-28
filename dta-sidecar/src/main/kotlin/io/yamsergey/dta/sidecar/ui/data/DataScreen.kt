package io.yamsergey.dta.sidecar.ui.data

import io.yamsergey.dta.sidecar.ui.Redraw
import io.yamsergey.dta.sidecar.ui.layOutNow
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.yamsergey.dta.sidecar.R
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.link.LinkState
import io.yamsergey.dta.sidecar.link.LinkStatus
import io.yamsergey.dta.sidecar.ui.DetailStack
import io.yamsergey.dta.sidecar.ui.Frame
import io.yamsergey.dta.sidecar.ui.Ui
import io.yamsergey.dta.sidecar.ui.kit.PaneHeader
import io.yamsergey.dta.sidecar.ui.kit.TopAppBar
import io.yamsergey.dta.sidecar.ui.kit.TwoPane

/**
 * The Data section (feature 081, US4): the stores by kind; a store opens as its keys or its tables, a table as its rows.
 * A small stack of screens inside the section ([DetailStack]): over the list on a phone, beside it from 600 dp; Back goes up one. Reading and writing run on the session's worker and the
 * views are updated on the main thread; while the app is not running the stores are read from files and nothing can change.
 */
class DataScreen(private val context: Context, private val session: SidecarSession, private val widthDp: Int, restore: Kept? = null) {
    /** What a screen built again takes over: the open store and, in a database, the open table. */
    class Kept(val store: DataListModel.StoreRow?, val table: String?, val sheet: Any? = null)

    private var openedStore: DataListModel.StoreRow? = null
    private var openedTable: String? = null
    private val ui = Ui(context)
    private val redraw = Redraw { rootScroll.layOutNow() }
    private val model = DataListModel(session.data, session.appLabel)
    private val open = DetailStack<Level>(Frame.twoPane(widthDp))
    /** What is open: beside the store list when wide, else the one thing on screen (the list itself with nothing open). */
    private val frame = FrameLayout(context)
    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val rootScroll = ScrollView(context).apply { addView(root) }

    /** One level under the list: its view and how to read it again. */
    private class Level(val view: View, val reload: () -> Unit, val keep: () -> Any? = { null }, val close: () -> Unit = {}, val reopen: (Any) -> Unit = {})

    val view: View = if (open.twoPane) TwoPane.of(context, ui, rootScroll, frame) else frame

    /** The count line for the top bar. */
    var subtitleListener: ((String) -> Unit)? = null

    init {
        model.onChange = { session.runOnMain { if (open.twoPane || open.depth == 0) renderRoot() } }
        show()
        renderRoot()
        restore?.store?.let {
            val table = restore.table
            open(it)
            if (table != null) openTable(it.id, table)
            restore.sheet?.let { sheet -> open.current?.reopen?.invoke(sheet) }
        }
    }

    fun keep() = Kept(openedStore, openedTable, open.current?.keep?.invoke())

    /** A screen built in this one's place opens the sheets again ([keep]). */
    fun closeSheets() { open.current?.close?.invoke() }

    fun onShown(status: LinkStatus) {
        if (status.state == LinkState.CONNECTING) return
        if (open.twoPane || open.depth == 0) loadRoot()
        open.current?.reload?.invoke()
    }

    fun onStatus(status: LinkStatus) = onShown(status)

    /** Back goes up one level; false with nothing open. */
    fun onBack(): Boolean {
        if (!open.back()) return false
        if (openedTable != null) openedTable = null else openedStore = null
        show()
        if (open.twoPane || open.depth == 0) {
            // A screen that was built with something open has not read the list yet.
            if (!model.state.loaded) loadRoot()
            renderRoot()
        }
        return true
    }

    private fun loadRoot() { session.worker.execute { model.load() } }

    private fun renderRoot() {
        val s = model.state
        redraw.of(listOf(s.shape, open.selected)) { buildRoot(s) }
        subtitleListener?.invoke(if (s.loaded) io.yamsergey.dta.present.Units.count(s.groups.sumOf { it.stores.size }, "store") else "")
    }

    private fun buildRoot(s: DataListModel.State) {
        root.removeAllViews()
        s.note?.let { root.addView(ui.note(it), margins()) }
        s.error?.let { root.addView(ui.label(it, 13f, ui.error).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }) }
        s.notes.forEach { root.addView(ui.note(it), margins()) }
        if (!s.loaded) root.addView(ui.label("Reading…", 14f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16)) })
        s.groups.forEach { g ->
            root.addView(ui.label(g.title, 13f, ui.accent, bold = true).apply { setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(4)) })
            g.none?.let { root.addView(ui.label(it, 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }) }
            g.stores.forEach { store ->
                val row = storeRow(store)
                root.addView(if (open.twoPane) TwoPane.row(context, ui, row, open.selected == store.id) { open(store) } else row)
            }
        }
        if (s.noStores) root.addView(ui.label(context.getString(R.string.dta_sidecar_computer_line), 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(12)) })
    }

    private fun storeRow(store: DataListModel.StoreRow): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
        minimumHeight = ui.dp(72)
        gravity = Gravity.CENTER_VERTICAL
        background = ui.pressable(0, 0)
        addView(ui.label(store.name, 16f, ui.text))
        addView(ui.label(store.subtitle, 14f, ui.muted))
        store.why?.let { addView(ui.label(it, 12f, ui.warn)) }
        setOnClickListener { open(store) }
    }

    private fun open(store: DataListModel.StoreRow) {
        if (store.opens != DataListModel.Opens.NOTHING) {
            openedStore = store
            openedTable = null
        }
        when (store.opens) {
            DataListModel.Opens.KEYS -> {
                val keys = KeyValueScreen(context, session, store.id)
                keys.load()
                @Suppress("UNCHECKED_CAST")
                level(store.id, store.name, Level(keys.view, { keys.load() }, keys::keep, keys::close, { keys.reopen(it as Pair<String, EditValueSheet.Typed>) }))
            }
            DataListModel.Opens.TABLES -> {
                val tables = TablesScreen(context, session, store.id) { table -> openTable(store.id, table) }
                tables.load()
                level(store.id, store.name, Level(tables.view, { tables.load() }))
            }
            DataListModel.Opens.NOTHING -> {}
        }
    }

    private fun openTable(store: String, table: String) {
        openedTable = table
        val rows = TableScreen(context, session, store, table, widthDp)
        rows.load()
        level(null, table, Level(rows.view, { rows.load() }, rows::keep, rows::close, { rows.reopen(it as RowSheet.Kept) }))
    }

    /** Opens [content] from the list's row [store], or one level under what is open (null). */
    private fun level(store: String?, title: String, of: Level) {
        val content = of.view
        val head = when {
            !open.twoPane -> TopAppBar(ui).also { it.title(title); it.onBack { onBack() } }.view
            store != null -> PaneHeader(ui, title).view
            else -> PaneHeader(ui, title, onBack = { onBack() }).view
        }
        val screen = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(head, ui.matchWidth())
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val level = Level(screen, of.reload, of.keep, of.close, of.reopen)
        if (store != null) open.open(store, level) else open.push(level)
        show()
        if (open.twoPane) renderRoot()
    }

    private fun show() {
        frame.removeAllViews()
        val current = open.current
        frame.addView(
            when {
                current != null -> current.view
                open.twoPane -> TwoPane.placeholder(context, ui, context.getString(R.string.dta_sidecar_pick_store))
                else -> rootScroll
            },
        )
        session.onPushed?.invoke(open.coversSection)
    }

    private fun margins() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4)) }
}
