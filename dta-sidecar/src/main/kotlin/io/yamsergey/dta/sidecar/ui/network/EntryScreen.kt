package io.yamsergey.dta.sidecar.ui.network

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui
import io.yamsergey.dta.sidecar.ui.layOutNow

/**
 * An entry: title and subtitle, the tabs Overview · Request · Response (a socket: Overview · Handshake · Messages),
 * and Share and Copy at the bottom. Reading runs on the session's worker; a failure is stated in place of the entry.
 */
class EntryScreen(
    private val context: Context,
    private val session: SidecarSession,
    private val item: NetworkListModel.Item,
    private val twoPane: Boolean,
    /** What the run holds, for Share's HAR line ("14 requests"). */
    /** Add rule: the rules sheet for this entry. */
    private val onAddRule: (EntryView) -> Unit,
    private val onClose: () -> Unit,
    /** A message's "Connection ›": opens the connection of that id. */
    private val onOpenConnection: (String) -> Unit = {},
) {
    /** What an entry built again takes over, for the tab it shows: the scroll position and each body by "id/part". */
    class Kept(val scrollY: Int, val bodies: Map<String, BodyView.Kept>, val socket: Socket? = null)

    /**
     * A socket as it was on the screen (FR-006): what was read, the messages drawn, those open under their rows, and the
     * message on top with its offset (rows change height with the density and the width; null: the page's top).
     */
    class Socket(val view: EntryView, val range: IntRange, val open: Set<String>, val top: String?, val offsetDp: Float, val following: Boolean = true)

    private val ui = Ui(context)
    private var scroller: ScrollView? = null
    private val bodies = LinkedHashMap<String, BodyView>()
    /** Handed in by [load] and not drawn yet: the entry is read first. */
    private var pending: Kept? = null
    private val bar = io.yamsergey.dta.sidecar.ui.kit.TopAppBar(ui)
    private val tabs = io.yamsergey.dta.sidecar.ui.kit.Tabs(ui) { showTab(it) }
    private val held = HeldRedraw()
    private val body = object : FrameLayout(context) {
        override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
            val action = event.actionMasked
            val end = action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL
            return held.touch(action == android.view.MotionEvent.ACTION_DOWN, end, { super.dispatchTouchEvent(event) }, { post(it) })
        }
    }
    private val actions = LinearLayout(context)
    private var loaded: EntryView? = null
    var tab = 0
        private set
    private var shown: String? = null
    private var heading = item.method + " " + item.path

    // The header of a phone is the screen's own top app bar (the activity's steps aside); beside the list it is two lines of text.
    private val twoPaneTitle = ui.label(heading, 16f, ui.text, bold = true, lines = 2)
    private val twoPaneSubtitle = ui.label("", 12f, ui.muted, lines = 1)

    val view: View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(ui.background)
        if (twoPane) {
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(8))
                addView(twoPaneTitle)
                addView(twoPaneSubtitle)
            }, ui.matchWidth())
        } else {
            bar.title(heading)
            bar.onBack { onClose() }
            addView(bar.view, ui.matchWidth())
        }
        addView(tabs.view, ui.matchWidth())
        addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(ui.divider())
        actions.orientation = LinearLayout.HORIZONTAL
        actions.gravity = Gravity.CENTER_VERTICAL
        actions.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
        addView(actions, ui.matchWidth())
    }

    /** Reads the entry off the main thread and shows [first] of its tabs. */
    fun load(first: Int = 0, restore: Kept? = null) {
        tab = first
        pending = restore
        restore?.socket?.let { s ->
            // Built again: what was read is shown, not the connection's latest read anew. An open one is read again from here.
            took(s.view)
            page = SocketPage(s.view, MessageWindow(s.view.messages.size, null).at(s.range), s.following)
            openRows += s.open
            showTab(first.coerceAtMost(tabNames(s.view).lastIndex))
            watch()
            return
        }
        body.removeAllViews()
        body.addView(ui.label("Reading…", 14f, ui.muted).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        session.worker.execute {
            val result = runCatching { EntryModel.load(session.network, item.id) }
            session.runOnMain {
                result.onSuccess { if (it.isMessage) { heading = it.title; twoPaneTitle.text = it.title }; took(it); showTab(first.coerceAtMost(tabNames(it).lastIndex)); watch() }
                    .onFailure { fail(it.message ?: it.javaClass.simpleName) }
            }
        }
    }

    /** [v] is what the screen shows from now on: the header counts the same read as the note under it. */
    private fun took(v: EntryView) {
        loaded = v
        setSubtitle(v.subtitle)
    }

    private val again = Runnable { readAgain() }

    /** While the socket is open (or the request unanswered) and this screen is shown, it is read again; [before]: what the last read replaced. */
    private fun watch(before: EntryView? = null) {
        view.removeCallbacks(again)
        val v = loaded ?: return
        if (EntryModel.readsOn(before, v) && !session.network.recorded) view.postDelayed(again, WATCH_MS)
    }

    private fun readAgain() {
        val v = loaded ?: return
        if (!view.isAttachedToWindow) return
        // Read back (by a tap, or a kept window): read where the drawn messages are, or they are not in the answer.
        val around = pageFor(v).readAround()
        session.worker.execute {
            // A read that failed leaves what is shown; the next one is tried.
            val fresh = runCatching { EntryModel.again(session.network, v, around = around) }.getOrNull()
            session.runOnMain {
                if (!view.isAttachedToWindow) return@runOnMain
                // A wider window came in meanwhile: this read is of what was; the reading goes on from the new one.
                if (loaded !== v) return@runOnMain watch()
                // D-400: the rows are rebuilt once no finger is on them; what was tapped meanwhile is taken first.
                held.run { if (loaded === v && fresh != null && fresh.detail != v.detail) redraw(v, fresh); watch(v) }
            }
        }
    }

    /** The same page with what is new: the scroll position, the open rows and the number of messages drawn stay. */
    private fun redraw(old: EntryView, fresh: EntryView) {
        val kept = keep()
        windowFor(old)
        if (page?.reread(old, fresh) != true) return
        pending = kept
        took(fresh)
        showTab(tab)
    }

    fun keep(): Kept = pending ?: Kept(scroller?.scrollY ?: 0, bodies.mapNotNull { (key, b) -> b.keep()?.let { key to it } }.toMap(), keepSocket())

    private fun keepSocket(): Socket? {
        val v = loaded?.takeIf { it.isSocket } ?: return null
        val w = windowFor(v)
        val y = scroller?.scrollY ?: 0
        val column = scroller?.getChildAt(0) as? ViewGroup
        // The first message's row not scrolled away, while the Messages tab is the one shown.
        val top = if (y == 0 || tab != 2) null else column?.let { c -> (0 until c.childCount).map(c::getChildAt).firstOrNull { it.tag is String && it.bottom > y } }
        return Socket(v, w.range, openRows.toSet(), top?.tag as String?, top?.let { (y - it.top) / context.resources.displayMetrics.density } ?: 0f, pageFor(v).following)
    }

    private fun bodyView(id: String, part: BodyPart, info: io.yamsergey.dta.protocol.network.BodyInfo): BodyView =
        BodyView(context, session, id, part, info, pending?.bodies?.get("$id/$part")).also { bodies["$id/$part"] = it }

    private fun fail(message: String) {
        body.removeAllViews()
        body.addView(ui.label(message, 14f, ui.error).apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16)) })
    }

    private fun tabNames(v: EntryView) = if (v.isMessage) listOf("Message") else if (v.isSocket) listOf("Overview", "Handshake", "Messages") else listOf("Overview", "Request", "Response")

    private fun setSubtitle(text: String) {
        if (twoPane) twoPaneSubtitle.text = text else bar.title(heading, text)
    }

    /** Draws a tab; whatever goes wrong drawing it is stated in its place, never a crash of the whole sidecar. */
    private fun showTab(i: Int) {
        try {
            drawTab(i)
        } catch (e: Exception) {
            fail("Couldn't show this: ${e.javaClass.simpleName}${e.message?.let { ": $it" }.orEmpty()}")
        }
    }

    private fun drawTab(i: Int) {
        val v = loaded ?: return
        tab = i
        tabs.view.visibility = if (v.isMessage) View.GONE else View.VISIBLE
        tabs.set(tabNames(v), i)
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(0, ui.dp(4), 0, ui.dp(16)) }
        shown = null
        bodies.clear()
        when {
            v.isMessage -> messagePage(column, v)
            i == 0 -> overview(column, v)
            v.isSocket && i == 1 -> side(column, v.request)
            v.isSocket -> messages(column, v)
            i == 1 -> side(column, v.request)
            else -> v.response?.let { side(column, it) }
        }
        val scroll = ScrollView(context).apply { addView(column) }
        scroller = scroll
        val anchor = pending?.socket?.takeIf { v.isSocket && i == 2 }
        pending?.scrollY?.takeIf { it > 0 }?.let { y ->
            // Once the page has its height.
            scroll.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                    v.removeOnLayoutChangeListener(this)
                    val row = anchor?.top?.let { column.findViewWithTag<View>(it) }
                    scroll.scrollTo(0, if (row == null) y else row.top + (anchor.offsetDp * context.resources.displayMetrics.density).toInt())
                }
            })
        }
        pending = null
        putPage(body.width, body.height, add = {
            body.removeAllViews()
            body.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }) { width, height ->
            scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            scroll.layout(0, 0, width, height)
        }
        renderActions(v)
    }

    /** Name and value lines; the value is code (monospace) only where it is a URL or a header, not "GET", "200" or a time. */
    private fun rows(column: LinearLayout, list: List<Row>, code: (Row) -> Boolean = { true }) {
        list.forEach { r ->
            column.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(ui.dp(16), ui.dp(3), ui.dp(16), ui.dp(3))
                addView(ui.label(r.name, 14f, ui.muted).apply { text = io.yamsergey.dta.sidecar.ui.kit.HyphenWrap.wrap(r.name, ui.dp(112)) { kotlin.math.ceil(paint.measureText(it)).toInt() } },
                    LinearLayout.LayoutParams(ui.dp(112), ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(ui.label(r.value, 14f, ui.text, mono = code(r)).apply { setTextIsSelectable(true) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
        }
    }

    private fun overview(column: LinearLayout, v: EntryView) {
        shown = v.entry.let { (it as? io.yamsergey.dta.protocol.network.HttpEntry)?.url ?: (it as? io.yamsergey.dta.protocol.network.WsConnectionEntry)?.url }
        rows(column, v.overview) { it.name == "URL" }
        if (v.interventions.isNotEmpty()) {
            column.addView(ui.label("Changed by", 12f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(4)) })
            v.interventions.forEach { column.addView(ui.label("✎ $it", 13f, ui.warn).apply { setPadding(ui.dp(16), ui.dp(2), ui.dp(16), ui.dp(2)) }) }
        }
    }

    /** A socket message: its facts, the link to its connection, and the payload as Formatted, Tree or Graph. */
    private fun messagePage(column: LinearLayout, v: EntryView) {
        rows(column, v.overview) { false }
        v.connectionId?.let { id ->
            column.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10))
                background = ui.pressable(0, 0)
                isClickable = true
                setOnClickListener { onOpenConnection(id) }
                addView(ui.label("Connection", 14f, ui.muted), LinearLayout.LayoutParams(ui.dp(112), ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(ui.label((v.connectionLabel ?: id) + " ›", 14f, ui.accent, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }, ui.matchWidth())
        }
        val info = v.messageBody
        if (info != null) {
            column.addView(ui.label("Message", 12f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(4)) })
            val bodyView = bodyView(item.id, BodyPart.MESSAGE, info)
            column.addView(bodyView.view, margins())
            bodyView.load()
            copyBody = { bodyView.text() }
        } else {
            column.addView(ui.label("No payload.", 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(6)) })
            copyBody = { null }
        }
    }

    private fun side(column: LinearLayout, s: Side) {
        s.note?.let { column.addView(ui.note(it), margins()) }
        if (s.headers.isEmpty()) column.addView(ui.label("No headers.", 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6)) })
        rows(column, s.headers)
        val info = s.body
        val part = s.part
        if (info != null && part != null) {
            column.addView(ui.label("Body", 12f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(4)) })
            val bodyView = bodyView(item.id, part, info)
            column.addView(bodyView.view, margins())
            bodyView.load()
            copyBody = { bodyView.text() }
        } else if (part != null) {
            column.addView(ui.label("No body.", 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(6)) })
            copyBody = { null }
        }
    }

    private var copyBody: () -> String? = { null }

    /** The messages opened under their rows: a page drawn again opens them again. */
    private val openRows = HashSet<String>()

    private companion object { const val WATCH_MS = 2_000L }

    /** The messages drawn: a page around the focused one or the latest, grown by "Earlier" and "Later" (all 1000 as views took seconds). */
    private var page: SocketPage? = null

    private fun pageFor(v: EntryView): SocketPage = page?.takeIf { it.view === v } ?: SocketPage(v).also { page = it }

    private fun windowFor(v: EntryView): MessageWindow = pageFor(v).window

    private val taps = TapQueue(::takeTap)

    /** One tap on "Earlier" / "Later", against what is shown now: draws a page more of what is loaded, else reads for it (true). */
    private fun takeTap(later: Boolean): Boolean {
        val v = loaded ?: return false
        when (pageFor(v).step(later)) {
            SocketPage.Step.DRAWN -> showTab(tab)
            SocketPage.Step.READ -> { loadMore(v, later); return true }
            SocketPage.Step.NONE -> {}
        }
        return false
    }

    /** Reads a wider window of the connection off the main thread ([later]: towards its end), keeping what the tab showed. */
    private fun loadMore(v: EntryView, later: Boolean) {
        session.worker.execute {
            val result = runCatching { EntryModel.more(session.network, v, later = later) }
            session.runOnMain {
                result.onSuccess { wider -> held.run { taken(v, wider, later) } }
                    .onFailure { page?.failed(); taps.clear(); fail(it.message ?: it.javaClass.simpleName) }
            }
        }
    }

    private fun taken(v: EntryView, wider: EntryView, later: Boolean) {
        // What is shown now: the open socket's read may have replaced [v] before the tap was taken.
        val shownNow = pageFor(loaded ?: v)
        shownNow.wider(wider, later)
        took(wider)
        showTab(tab)
        taps.done()
    }

    private fun messages(column: LinearLayout, v: EntryView) {
        if (v.messages.isEmpty()) column.addView(ui.label("No messages yet.", 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) })
        val w = windowFor(v)
        v.noteFor(w.range)?.let { column.addView(ui.note(it), margins()) }
        if (w.hiddenBefore == 0 && v.messagesBefore > 0) column.addView(ui.textButton("Earlier messages › (${v.messagesBefore} not loaded)") { taps.tap(later = false) }, margins())
        if (w.hiddenBefore > 0) column.addView(ui.textButton("Earlier messages (${w.hiddenBefore})") { taps.tap(later = false) }, margins())
        v.messages.slice(w.range).forEach { m ->
            val expanded = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
            fun openPayload() {
                if (expanded.childCount == 0) {
                    val b = bodyView(m.id, BodyPart.MESSAGE, m.body)
                    expanded.addView(b.view, margins())
                    b.load()
                }
                expanded.visibility = View.VISIBLE
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6))
                isClickable = true
                addView(ui.label(m.arrow, 14f, if (m.arrow == "↑") ui.accent else ui.socket, bold = true), LinearLayout.LayoutParams(ui.dp(24), ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(ui.label(m.preview, 12.5f, ui.text, mono = true, lines = 2), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(ui.label(m.time, 11f, ui.muted).apply { gravity = Gravity.END })
                    addView(ui.label(m.size, 11f, ui.muted).apply { gravity = Gravity.END })
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = ui.dp(8) })
                setOnClickListener {
                    if (expanded.visibility == View.VISIBLE) { expanded.visibility = View.GONE; openRows -= m.id }
                    else { openRows += m.id; openPayload() }
                }
            }
            row.tag = m.id
            column.addView(row)
            column.addView(expanded)
            if (m.id in openRows) openPayload()
        }
        if (w.hiddenAfter > 0) column.addView(ui.textButton("Later messages (${w.hiddenAfter})") { taps.tap(later = true) }, margins())
        if (w.hiddenAfter == 0 && v.messagesAfter > 0) column.addView(ui.textButton("Later messages › (${v.messagesAfter} not loaded)") { taps.tap(later = true) }, margins())
    }

    private fun margins() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4)) }

    /** The buttons stay while the entry is read again; each acts on what is shown when it is tapped. */
    private val actionsDrawn = io.yamsergey.dta.sidecar.ui.Redraw { actions.layOutNow() }

    private fun renderActions(v: EntryView) = actionsDrawn.of(v.entry.id) {
        actions.removeAllViews()
        actions.addView(ui.button("Add rule", tonal = true, icon = io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_schedule) { onAddRule(loaded ?: v) })
        actions.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        actions.addView(ui.textButton("Share") { ShareSheet(context, session, loaded ?: v).show() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = ui.dp(4) })
        actions.addView(ui.textButton("Copy") { copy(loaded ?: v) })
    }

    private fun copy(v: EntryView) {
        val text = (if (tab == 0 && !v.isMessage) shown else copyBody()) ?: shown ?: return
        OutgoingText.copyRefusal(text, shareable = !v.isSocket)?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show(); return }
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("DTA", text))
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }
}
