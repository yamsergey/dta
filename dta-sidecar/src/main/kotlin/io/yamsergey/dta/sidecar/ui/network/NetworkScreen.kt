package io.yamsergey.dta.sidecar.ui.network

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import io.yamsergey.dta.present.network.EntryKind
import io.yamsergey.dta.sidecar.R
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.link.LinkState
import io.yamsergey.dta.sidecar.link.LinkStatus
import io.yamsergey.dta.sidecar.ui.Frame
import io.yamsergey.dta.sidecar.ui.Ui
import io.yamsergey.dta.sidecar.ui.kit.searchBar
import io.yamsergey.dta.sidecar.ui.rules.AddRuleModel
import io.yamsergey.dta.sidecar.ui.rules.AddRuleSheet
import io.yamsergey.dta.sidecar.ui.rules.RulesModel
import io.yamsergey.dta.sidecar.ui.rules.RulesScreen

/**
 * The Network section (feature 081, US1): the list with search and chips, and the entry beside it from 600 dp wide or
 * over it on a phone. All reading runs on the session's worker; the views are updated on the main thread.
 */
class NetworkScreen(private val context: Context, private val session: SidecarSession, widthDp: Int, restore: Kept? = null) {
    /** What a screen built again takes over: the query, the chips, the open detail with its tab, and whether the Rules screen was open. */
    class Kept(val search: String, val chips: Set<NetworkListModel.Chip>, val pages: List<NetworkListModel.Item>, val tab: Int, val rules: Boolean, val sheet: AddRuleSheet.Kept?, val entry: EntryScreen.Kept?, val list: NetworkListModel.Listing,
        /** The rule the open "Remove?" question is about. */
        val removing: RulesModel.Row? = null) {
        /** The list as it was, without the Rules screen, an entry or a sheet over it. */
        fun listOnly() = Kept(search, chips, pages, 0, false, null, null, list)
    }

    private val ui = Ui(context)
    private val main = Handler(Looper.getMainLooper())

    /** The list is drawn at most four times a second, however fast a socket writes. */
    private val renderGate = RenderGate(250, System::currentTimeMillis, { delay, task -> main.postDelayed(task, delay) }) {
        try { render() } catch (e: Exception) { problem.text = "Couldn't draw the list: ${e.javaClass.simpleName}${e.message?.let { ": $it" }.orEmpty()}"; problem.visibility = View.VISIBLE }
    }
    private val twoPane = Frame.twoPane(widthDp)
    val model = NetworkListModel(session.network, post = { task -> session.worker.execute(task) }, later = { delay, task -> main.postDelayed(task, delay) },
        saved = SavedChips(session.filters, session.savedOff))

    /** The computer's saved filters (FR-014): their own row under the quick chips. */
    private val savedRow = SavedRow(context, ui) { word -> session.worker.execute { model.toggleSaved(word) } }

    /** The app's rules (US3): the bar under the chips says how many are on, the Rules screen lists them. */
    val rules = RulesModel(session.scripts, context.getString(R.string.dta_sidecar_note_not_running, session.appLabel), context.getString(R.string.dta_sidecar_rules_note_paused, session.appLabel), context.getString(R.string.dta_sidecar_rules_note_silent, session.appLabel), post = { task -> session.worker.execute(task) })
    private val rulesHost = FrameLayout(context)
    private var rulesScreen: RulesScreen? = null
    /** The Add rule sheet, when one was opened; it may be closed by now. */
    private var sheet: AddRuleSheet? = null

    val view: View
    private val list = LiveListView(context)

    // Live rows arrive above a list the person has scrolled: the row on top stays where it is and the new ones are counted in a pill.
    private var shownIds: List<String> = emptyList()
    private var newRows = 0
    private val hold = ListHold()
    private val newPill = ui.label("", 14f, ui.onContainer, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(ui.dp(16), 0, ui.dp(16), 0)
        background = ui.pressable(ui.container, 20)
        elevation = ui.dp(4).toFloat()
        isClickable = true
        visibility = View.GONE
        setOnClickListener { list.setSelection(0); newRows = 0; visibility = View.GONE }
    }

    /** The list stays as drawn while a finger is on it: longer than the pressed state the platform runs the click after. */
    private val touch = TouchHold(android.view.ViewConfiguration.getPressedStateDuration() + 100L, { delay, task -> main.postDelayed(task, delay) }) { renderGate.request() }
    private val adapter = Rows()
    private val search = EditText(context)
    private val chips = LinearLayout(context)
    private val count = ui.label("", 12f, ui.muted)
    private val problem = ui.label("", 12f, ui.error)
    private val note = ui.note("")
    private val empty = ui.label("", 14f, ui.muted)
    private val rulesBar = ui.label("", 13f, ui.text)
    private val detailHost = FrameLayout(context)
    private val listPane = LinearLayout(context)
    private var selected: String? = null
    private var detail: EntryScreen? = null
    private var pendingSearch: Runnable? = null
    @Volatile private var searchGeneration = 0
    private var showingDetail = false
    /** The list and what is open beside or over it; the rules screen lies over this. */
    private lateinit var inner: View
    private val history = DetailHistory<NetworkListModel.Item>()
    private var retry: Runnable? = null
    private var chipsShown: Set<NetworkListModel.Chip>? = null
    /** What the ListView draws: replaced here, on the main thread, never by the worker (a count that changes under the ListView crashes it). */
    private val snapshot = RowsSnapshot<NetworkListModel.Item>()
    /** The top bar's count is told whenever the list changes. */
    var subtitleListener: ((NetworkListModel.State) -> Unit)? = null

    init {
        model.onChange = { renderGate.request() }
        rules.onChange = { main.post { renderRules() } }
        rulesBar.apply {
            setTextColor(ui.onContainer)
            background = ui.pressable(ui.container, 12)
            setPadding(ui.dp(16), ui.dp(12), ui.dp(12), ui.dp(12))
            gravity = Gravity.CENTER_VERTICAL
            compoundDrawablePadding = ui.dp(12)
            setCompoundDrawablesRelative(ui.icon(R.drawable.dta_sidecar_ic_schedule, ui.onContainer), null, ui.icon(R.drawable.dta_sidecar_ic_chevron_right, ui.onContainer), null)
            isClickable = true
            setOnClickListener { openRules() }
        }
        rulesHost.visibility = View.GONE
        listPane.orientation = LinearLayout.VERTICAL
        note.visibility = View.GONE
        listPane.addView(note, margins())
        restore?.let { model.restore(it.search, it.chips, it.list) }
        search.apply {
            // Before the watcher: the restored text is the model's already.
            setText(restore?.search.orEmpty())
            hint = context.getString(R.string.dta_sidecar_search_hint)
            setHintTextColor(ui.muted)
            setTextColor(ui.text)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = searchChanged(s?.toString().orEmpty())
            })
        }
        listPane.addView(ui.searchBar(search), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(56)).apply { setMargins(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(8)) })
        val chipScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(chips) }
        chips.orientation = LinearLayout.HORIZONTAL
        chips.setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(8))
        listPane.addView(chipScroll, ui.matchWidth())
        listPane.addView(savedRow.view, ui.matchWidth())
        rulesBar.visibility = View.GONE
        listPane.addView(rulesBar, margins())
        listPane.addView(count.apply { setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(4)) }, ui.matchWidth())
        problem.visibility = View.GONE
        listPane.addView(problem.apply { setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(4)) }, ui.matchWidth())
        list.apply {
            adapter = this@NetworkScreen.adapter
            divider = null
            setOnItemClickListener { _, _, position, _ -> open(snapshot.getOrNull(position)) }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> touch.down()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touch.up()
                }
                false
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(v: AbsListView?, s: Int) {}
                override fun onScroll(v: AbsListView?, first: Int, visible: Int, total: Int) {
                    if (first == 0 && newRows > 0) { newRows = 0; newPill.visibility = View.GONE }
                    if (total > 0 && first + visible >= total - 5 && model.state.hasMore) session.worker.execute { model.loadMore() }
                }
            })
        }
        val listFrame = FrameLayout(context)
        listFrame.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        listFrame.addView(newPill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(40), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = ui.dp(8) })
        listFrame.addView(empty.apply { gravity = Gravity.CENTER; setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24)) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        listPane.addView(listFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        inner = if (twoPane) {
            io.yamsergey.dta.sidecar.ui.kit.TwoPane.of(context, ui, listPane, detailHost)
        } else {
            FrameLayout(context).apply {
                addView(listPane, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                addView(detailHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                detailHost.setBackgroundColor(ui.color(R.color.dta_sidecar_background))
                detailHost.visibility = View.GONE
            }
        }
        view = FrameLayout(context).apply {
            addView(inner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(rulesHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        detailHost.isClickable = true
        if (Build.VERSION.SDK_INT >= 26) detailHost.defaultFocusHighlightEnabled = false
        showPlaceholder()
        renderChips()
        render()
        restore?.takeIf { it.pages.isNotEmpty() }?.let {
            history.restore(it.pages)
            val page = it.pages.last()
            selected = page.id
            show(page, it.tab, it.entry)
        }
        if (restore?.rules == true) openRules()
        restore?.removing?.let { rulesScreen?.ask(it) }
        restore?.sheet?.let { showAddRule(it.model, it.from, it) }
    }

    fun keep() = Kept(search.text.toString(), model.state.chips, history.all, detail?.tab ?: 0, rulesScreen != null, sheet?.keep(), detail?.keep(), model.listing(), rulesScreen?.asking())

    private fun margins() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(8)) }

    /** The screen is in front: read the list and follow the app (or read what it recorded). */
    fun onShown(status: LinkStatus) {
        // Connecting: the answer comes with the next status; the recorded run would only flash first.
        if (status.state == LinkState.CONNECTING) return
        session.worker.execute { refreshAndFollow(status) }
    }

    /** Reads the list, then follows the app's feed; with no list there is nothing to follow yet. */
    private fun refreshAndFollow(status: LinkStatus) {
        model.reread()
        if (status.state == LinkState.RUNNING && model.state.error == null) model.startLive() else model.stopLive()
        rules.start()
    }

    fun onHidden() {
        retry?.let(main::removeCallbacks)
        retry = null
        session.worker.execute { model.stopLive(); rules.stop() }
    }

    /** The app is running but did not answer (reading its history after a start): ask again in a moment, not once and never. */
    private fun retryIfBusy(s: NetworkListModel.State) {
        if (s.error == null || retry != null || session.link.status.state != LinkState.RUNNING) return
        val task = Runnable { retry = null; session.worker.execute { refreshAndFollow(session.link.status) } }
        retry = task
        main.postDelayed(task, RETRY_MS)
    }

    /** The link changed: the list is read again, from the app or from its files. */
    fun onStatus(status: LinkStatus) {
        renderNote(status)
        if (status.state != LinkState.CONNECTING) sheet?.onStatus()
        // At once, on this thread: the worker that reads the rules again may be waiting for the app.
        rulesScreen?.render()
        onShown(status)
    }

    /** Back closes the entry on a phone; false when there is nothing to close. */
    fun onBack(): Boolean {
        if (rulesHost.visibility == View.VISIBLE) { closeRules(); return true }
        // Two panes: the first Back clears the selection, the next one leaves.
        if (showingDetail && (!twoPane || history.current != null)) { stepBack(); return true }
        return false
    }

    fun renderNote(status: LinkStatus) {
        val name = session.appLabel
        val text = when (status.state) {
            LinkState.NOT_RUNNING -> context.getString(R.string.dta_sidecar_note_not_running, name)
            LinkState.PAUSED -> context.getString(if (status.silent) R.string.dta_sidecar_note_silent else R.string.dta_sidecar_note_paused, name)
            LinkState.INCOMPATIBLE -> context.getString(R.string.dta_sidecar_note_incompatible, name, status.reason ?: "unknown")
            else -> null
        }
        note.text = text.orEmpty()
        note.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    private fun searchChanged(text: String) {
        pendingSearch?.let(main::removeCallbacks)
        val mine = ++searchGeneration
        val task = Runnable {
            val apply = model.typed(text)
            session.worker.execute { apply(mine == searchGeneration) }
        }
        pendingSearch = task
        main.postDelayed(task, 300)
    }

    private fun renderChips() {
        // Only when the chips changed: rebuilding them per record is main-thread work for nothing.
        if (chipsShown == model.state.chips && chips.childCount > 0) return
        chipsShown = model.state.chips
        chips.removeAllViews()
        val all = ui.chip(context.getString(R.string.dta_sidecar_chip_all), model.state.chips.isEmpty()) { model.state.chips.forEach(::choose) }
        chips.addView(all, chipParams())
        NetworkListModel.Chip.entries.forEach { chip ->
            chips.addView(ui.chip(chip.label, chip in model.state.chips) { choose(chip) }, chipParams())
        }
    }

    private fun choose(chip: NetworkListModel.Chip) {
        val apply = model.choose(chip)
        session.worker.execute { apply() }
    }

    private fun chipParams() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.chipHeight).apply { rightMargin = ui.dp(8) }

    /** The rows say something else now (new data, another one selected); [list.settle] lays them out before a finger can land. */
    private fun redrawRows(settle: Boolean = true) {
        adapter.notifyDataSetChanged()
        if (settle) list.settle()
    }

    private fun drawList(items: List<NetworkListModel.Item>) {
        if (!touch.admit()) return
        val ids = items.map { it.id }
        val first = list.firstVisiblePosition
        val anchorId = if (first > 0) shownIds.getOrNull(first) else null
        val top = if (list.childCount > 0) list.getChildAt(0).top else 0
        snapshot.publish(items)
        redrawRows(settle = false)
        if (anchorId != null) {
            val kept = LiveAnchor.keep(shownIds, ids, anchorId)
            if (kept != null) { list.setSelectionFromTop(kept.index, top); newRows += kept.added } else { list.setSelection(0); newRows = 0 }
        } else newRows = 0
        shownIds = ids
        newPill.text = "$newRows new ↑"
        newPill.visibility = if (newRows > 0) View.VISIBLE else View.GONE
        // Once the row on top is where it belongs (and its newcomers are counted).
        list.settle()
    }

    private fun render() {
        val s = model.state
        renderChips()
        savedRow.render(s.saved)
        drawList(s.items)
        count.text = model.countLine
        val trouble = s.problem ?: s.error ?: s.savedError
        problem.text = trouble ?: ""
        problem.visibility = if (trouble != null) View.VISIBLE else View.GONE
        empty.text = when {
            !s.loaded || s.items.isNotEmpty() -> ""
            (s.saved?.onCount ?: 0) > 0 && s.search.isBlank() && s.chips.isEmpty() -> context.getString(R.string.dta_sidecar_saved_hide_all)
            s.filtered -> context.getString(R.string.dta_sidecar_no_match)
            s.noRequestsYet -> context.getString(R.string.dta_sidecar_no_requests) + "\n\n" + context.getString(R.string.dta_sidecar_computer_line)
            else -> context.getString(R.string.dta_sidecar_no_requests)
        }
        empty.visibility = if (empty.text.isEmpty()) View.GONE else View.VISIBLE
        subtitleListener?.invoke(s)
        retryIfBusy(s)
    }


    private fun showPlaceholder() {
        detailHost.removeAllViews()
        if (twoPane) detailHost.addView(ui.label(context.getString(R.string.dta_sidecar_pick_request), 14f, ui.muted).apply { gravity = Gravity.CENTER },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** [item] is the row as drawn: a busy socket may have pushed it out of the model meanwhile. */
    private fun open(item: NetworkListModel.Item?) {
        item ?: return
        selected = item.id
        redrawRows()
        history.open(item)
        show(item)
    }

    /** A message's "Connection ›": the connection's own detail, found in the list or read from the app. */
    private fun openConnection(id: String) {
        model.state.items.firstOrNull { it.id == id }?.let { selected = id; redrawRows(); history.push(it); show(it); return }
        session.worker.execute {
            val entry = runCatching { session.network.entry(id, null, 1).entry }.getOrNull() ?: return@execute
            main.post { val item = model.itemFor(entry); selected = id; redrawRows(); history.push(item); show(item) }
        }
    }

    private fun show(item: NetworkListModel.Item, tab: Int = 0, kept: EntryScreen.Kept? = null) {
        val screen = EntryScreen(context, session, item, twoPane, onAddRule = ::addRuleFor, onClose = { stepBack() }, onOpenConnection = ::openConnection)
        detail = screen
        detailHost.removeAllViews()
        detailHost.addView(screen.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        detailHost.visibility = View.VISIBLE
        showingDetail = true
        if (!twoPane) session.onPushed?.invoke(true)
        cover()
        screen.load(tab, kept)
    }

    /** The rules bar and the Rules screen follow the rules model. */
    private fun renderRules() {
        val bar = rules.state.bar
        rulesBar.text = bar.orEmpty()
        rulesBar.visibility = if (bar == null) View.GONE else View.VISIBLE
        rulesScreen?.render()
    }

    /** Opens the Rules screen over the list (the "Rules" shortcut and the bar). */
    fun openRules() {
        val screen = rulesScreen ?: RulesScreen(context, session, rules, { session.link.status.state }, onClose = { closeRules() }, onNewRule = { showAddRule(AddRuleModel.blank(socket = false), from = null) }).also { rulesScreen = it }
        rulesHost.removeAllViews()
        rulesHost.addView(screen.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rulesHost.visibility = View.VISIBLE
        cover()
        session.onPushed?.invoke(true)
        screen.render()
        session.worker.execute { rules.refresh() }
    }

    private fun closeRules() {
        rulesHost.visibility = View.GONE
        if (!(showingDetail && !twoPane)) session.onPushed?.invoke(false)
        rulesHost.removeAllViews()
        rulesScreen = null
        cover()
    }

    /** Add rule from an entry: a request offers request rules, a WebSocket offers socket rules. */
    private fun addRuleFor(v: EntryView) {
        val entry = v.entry
        val (model, from) = when (entry) {
            is io.yamsergey.dta.protocol.network.HttpEntry -> AddRuleModel.forHttp(entry.method, entry.url) to "${entry.method} ${entry.url}"
            is io.yamsergey.dta.protocol.network.WsConnectionEntry -> AddRuleModel.forSocket(entry.url) to entry.url
            // A message: the rules of its socket.
            is io.yamsergey.dta.protocol.network.WsMessageEntry -> {
                val url = entry.url
                if (url == null) { android.widget.Toast.makeText(context, "Open the connection to add a rule for its socket.", android.widget.Toast.LENGTH_SHORT).show(); return }
                AddRuleModel.forSocket(url) to url
            }
            else -> { android.widget.Toast.makeText(context, "Rules apply to a request or a WebSocket connection.", android.widget.Toast.LENGTH_SHORT).show(); return }
        }
        showAddRule(model, from.take(80))
    }

    private fun showAddRule(model: AddRuleModel, from: String?, kept: AddRuleSheet.Kept? = null) {
        sheet = AddRuleSheet(context, session, rules, model, from, onDone = { rulesScreen?.render() }, restore = kept).also { it.show() }
    }

    /** The screen goes away: after [keep], its sheet and question go with it. */
    fun closeSheet() {
        rulesScreen?.closeQuestion()
        sheet?.dismiss()
        sheet = null
    }

    /** Back in the detail (the key, the gesture or the top bar's arrow): the page shown before, or the list. */
    private fun stepBack() {
        val previous = history.back()
        if (previous == null) { closeDetail(); return }
        selected = previous.id
        redrawRows()
        show(previous)
    }

    private fun closeDetail() {
        history.clear()
        detail = null
        selected = null
        showingDetail = false
        showPlaceholder()
        if (!twoPane) { detailHost.visibility = View.GONE; if (rulesHost.visibility != View.VISIBLE) session.onPushed?.invoke(false) }
        cover()
        redrawRows()
    }

    /**
     * What lies under another screen is made invisible: it keeps its place and state, but takes no focus and no typed text
     * and is not in the accessibility tree; the keyboard open for the search field goes with it.
     */
    private fun cover() {
        val typing = search.hasFocus()
        val layers = Layers.of(rulesHost.visibility == View.VISIBLE, showingDetail, twoPane)
        if (!(layers.screen && layers.list)) hold.hide(shownIds, list.firstVisiblePosition, list.getChildAt(0)?.top ?: 0)
        // After the layout that gives the list its size back: a ListView whose size changes forgets a place set before it.
        else hold.show(shownIds)?.let { list.post { list.setSelectionFromTop(it.index, it.top) } }
        inner.visibility = if (layers.screen) View.VISIBLE else View.INVISIBLE
        listPane.visibility = if (layers.list) View.VISIBLE else View.INVISIBLE
        if (typing && !(layers.screen && layers.list)) {
            search.clearFocus()
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    /** The list's rows, recycled by the ListView. */
    private companion object { const val RETRY_MS = 3_000L }

    private inner class Rows : BaseAdapter() {
        override fun getCount() = snapshot.count
        override fun getItem(position: Int) = snapshot.get(position)
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? RowView) ?: RowView(context, ui)
            val item = snapshot.get(position)
            row.bind(item, item.id == selected)
            return row
        }
    }
}

/**
 * One request row (Material 3 two-line list item, 72 dp): a 40 dp status badge (2xx Green, 4xx Peach, 5xx and failures Red,
 * WebSocket Blue, on a tint of the same colour), the method and path (the path in monospace, the query in its own colour),
 * host and library, and the time, duration and size on the right. A selected row is on the accent container with a 4 dp accent
 * bar at its edge.
 */
class RowView(context: Context, private val ui: Ui) : LinearLayout(context) {
    private val bar = View(context)
    private val status = ui.label("", 13f, ui.statusOk, bold = true).apply { gravity = Gravity.CENTER }
    // The whole path and query (never cut); a message's payload is one line.
    private val path = ui.label("", 16f, ui.text)
    private val source = ui.label("", 14f, ui.muted, lines = 1)
    /** What a rule or script did, on a line of its own: a long path cannot push it out of sight. */
    private val mark = ui.label("", 13f, ui.warn).apply { visibility = View.GONE }
    // No ellipsis on these two: in a wrapped column a recycled row would keep the width of its last text.
    private val time = ui.label("", 12f, ui.muted).apply { gravity = Gravity.END }
    private val timing = ui.label("", 12f, ui.muted).apply { gravity = Gravity.END }

    // What the recycled row shows now: only what changed is set again (new drawables and spans per bind made fast scrolling heavy).
    private var shownTone = 0
    private var shownSelected: Boolean? = null
    private var shownMessage: Boolean? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ui.dp(72)
        setPadding(0, ui.dp(8), ui.dp(16), ui.dp(8))
        addView(bar, LayoutParams(ui.dp(4), ui.dp(40)).apply { rightMargin = ui.dp(12) })
        addView(status, LayoutParams(ui.dp(40), ui.dp(40)).apply { rightMargin = ui.dp(12) })
        addView(LinearLayout(context).apply { orientation = VERTICAL; addView(path); addView(source); addView(mark) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(LinearLayout(context).apply { orientation = VERTICAL; addView(time); addView(timing) }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = ui.dp(12) })
    }

    fun bind(item: NetworkListModel.Item, selected: Boolean) {
        if (item.isMessage) { bindMessage(item, selected); return }
        val socket = item.row.kind == EntryKind.WS_CONNECTION
        if (shownMessage != false) {
            path.typeface = android.graphics.Typeface.DEFAULT
            path.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
            path.maxLines = Int.MAX_VALUE
            path.ellipsize = null
            shownMessage = false; shownTone = 0
        }
        status.text = item.statusCell
        status.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (item.statusCell.length > 3 && item.statusCell != "WS") 11f else 13f)
        val tone = when {
            socket -> ui.statusSocket
            item.row.outcome.token == "status-server" -> ui.statusServer
            item.row.outcome.token == "status-client" -> ui.statusClient
            item.status == "pending" -> ui.muted
            item.row.outcome.statement != null -> ui.statusServer
            else -> ui.statusOk
        }
        if (tone != shownTone) {
            status.setTextColor(tone)
            status.background = ui.rounded((tone and 0x00FFFFFF) or 0x29000000, 12)
            shownTone = tone
        }
        path.text = pathText(item)
        item.changed?.let { mark.text = "✎ $it" }
        mark.visibility = if (item.changed == null) View.GONE else View.VISIBLE
        source.text = if (socket) listOf(item.timing, item.status.removePrefix("101 · ")).filter { it.isNotEmpty() }.joinToString(" · ") else item.source
        time.text = item.time
        timing.text = if (socket) item.status.removePrefix("101 · ") else item.timing
        paintSelection(selected)
    }

    /** A socket message: ↓ received (blue) or ↑ sent (accent) in the badge, the payload in monospace, "WS /v2 · 310 B" and the time. */
    private fun bindMessage(item: NetworkListModel.Item, selected: Boolean) {
        val tone = if (item.arrow == "↑") ui.accent else ui.statusSocket
        if (shownMessage != true) {
            status.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
            path.typeface = android.graphics.Typeface.MONOSPACE
            path.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            path.maxLines = 1
            path.ellipsize = android.text.TextUtils.TruncateAt.END
            shownMessage = true; shownTone = 0
        }
        status.text = item.arrow
        if (tone != shownTone) {
            status.setTextColor(tone)
            status.background = ui.rounded((tone and 0x00FFFFFF) or 0x29000000, 12)
            shownTone = tone
        }
        path.text = item.preview
        item.changed?.let { mark.text = "✎ $it" }
        mark.visibility = if (item.changed == null) View.GONE else View.VISIBLE
        source.text = item.messageSource
        time.text = item.time
        timing.text = ""
        paintSelection(selected)
    }

    private fun paintSelection(selected: Boolean) {
        if (shownSelected == selected) return
        shownSelected = selected
        bar.setBackgroundColor(if (selected) ui.accent else 0)
        background = ui.pressable(if (selected) ui.container else 0, 0)
    }

    private fun pathText(item: NetworkListModel.Item): CharSequence {
        val method = if (item.row.kind == EntryKind.WS_CONNECTION) "" else item.method + " "
        val full = method + item.path
        val s = SpannableString(full)
        // The URL is code: monospace at 13 sp; the method stays in the text face.
        s.setSpan(TypefaceSpan("monospace"), method.length, full.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(AbsoluteSizeSpan(13, true), method.length, full.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val q = full.indexOf('?')
        if (q >= 0) s.setSpan(ForegroundColorSpan(ui.string), q, full.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return s
    }
}

/**
 * A ListView that lays its rows out as soon as they are changed. Between `notifyDataSetChanged` and the next frame's
 * layout it ignores a press (no click follows), which a busy socket hit several times a minute.
 */
private class LiveListView(context: Context) : ListView(context) {
    fun settle() { if (isLaidOut) layoutChildren() }
}
