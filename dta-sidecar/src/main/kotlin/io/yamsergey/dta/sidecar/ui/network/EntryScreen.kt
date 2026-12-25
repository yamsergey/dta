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
    private val runCount: () -> String,
    /** Add rule: the rules sheet for this entry. */
    private val onAddRule: (EntryView) -> Unit,
    private val onClose: () -> Unit,
) {
    private val ui = Ui(context)
    private val title = ui.label(item.method + " " + item.path, 16f, ui.text, bold = true, lines = 2)
    private val subtitle = ui.label("", 12f, ui.muted, lines = 1)
    private val tabs = LinearLayout(context)
    private val body = FrameLayout(context)
    private val actions = LinearLayout(context)
    private var loaded: EntryView? = null
    private var tab = 0
    private var shown: String? = null

    val view: View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(8), ui.dp(8), ui.dp(12), ui.dp(4))
            if (!twoPane) addView(ui.label("←", 22f, ui.muted).apply {
                gravity = Gravity.CENTER
                contentDescription = "Back"
                isClickable = true
                setOnClickListener { onClose() }
            }, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
            addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(subtitle) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = if (twoPane) ui.dp(8) else 0 })
        }
        addView(top, ui.matchWidth())
        tabs.orientation = LinearLayout.HORIZONTAL
        addView(tabs, ui.matchWidth())
        addView(ui.divider())
        addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(ui.divider())
        actions.orientation = LinearLayout.HORIZONTAL
        actions.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
        addView(actions, ui.matchWidth())
    }

    /** Reads the entry off the main thread. */
    fun load() {
        body.removeAllViews()
        body.addView(ui.label("Reading…", 14f, ui.muted).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        session.worker.execute {
            val result = runCatching { EntryModel.load(session.network, item.id) }
            session.runOnMain {
                result.onSuccess { loaded = it; if (it.focusMessageId != null || it.initialTab != 0) title.text = it.title; subtitle.text = it.subtitle; tab = it.initialTab; renderTabs(); showTab(it.initialTab) }
                    .onFailure { fail(it.message ?: it.javaClass.simpleName) }
            }
        }
    }

    private fun fail(message: String) {
        body.removeAllViews()
        body.addView(ui.label(message, 14f, ui.error).apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16)) })
    }

    private fun tabNames(v: EntryView) = if (v.isSocket) listOf("Overview", "Handshake", "Messages") else listOf("Overview", "Request", "Response")

    private fun renderTabs() {
        val v = loaded ?: return
        tabs.removeAllViews()
        tabNames(v).forEachIndexed { i, name ->
            tabs.addView(ui.label(name, 13f, if (i == tab) ui.accent else ui.muted, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, ui.dp(10), 0, ui.dp(10))
                isClickable = true
                setOnClickListener { showTab(i) }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun showTab(i: Int) {
        val v = loaded ?: return
        tab = i
        renderTabs()
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(0, ui.dp(4), 0, ui.dp(16)) }
        shown = null
        when {
            i == 0 -> overview(column, v)
            v.isSocket && i == 1 -> side(column, v.request)
            v.isSocket -> messages(column, v)
            i == 1 -> side(column, v.request)
            else -> v.response?.let { side(column, it) }
        }
        body.removeAllViews()
        val scroller = ScrollView(context).apply { addView(column) }
        body.addView(scroller, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // A message row opened this: the tab is scrolled to that message.
        focusRow?.let { row -> scroller.post { scroller.scrollTo(0, (row.top - ui.dp(8)).coerceAtLeast(0)) } }
        renderActions(v)
    }

    private fun rows(column: LinearLayout, list: List<Row>) {
        list.forEach { r ->
            column.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(ui.dp(16), ui.dp(3), ui.dp(16), ui.dp(3))
                addView(ui.label(r.name, 13f, ui.muted), LinearLayout.LayoutParams(ui.dp(104), ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(ui.label(r.value, 12.5f, ui.text, mono = true).apply { setTextIsSelectable(true) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
        }
    }

    private fun overview(column: LinearLayout, v: EntryView) {
        shown = v.entry.let { (it as? io.yamsergey.dta.protocol.network.HttpEntry)?.url ?: (it as? io.yamsergey.dta.protocol.network.WsConnectionEntry)?.url }
        rows(column, v.overview)
        if (v.interventions.isNotEmpty()) {
            column.addView(ui.label("Changed by", 12f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(4)) })
            v.interventions.forEach { column.addView(ui.label("✎ $it", 13f, ui.warn).apply { setPadding(ui.dp(16), ui.dp(2), ui.dp(16), ui.dp(2)) }) }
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
            val bodyView = BodyView(context, session, item.id, part, info)
            column.addView(bodyView.view, margins())
            bodyView.load()
            copyBody = { bodyView.text() }
        } else if (part != null) {
            column.addView(ui.label("No body.", 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(6)) })
            copyBody = { null }
        }
    }

    private var copyBody: () -> String? = { null }

    private var focusRow: View? = null

    private fun messages(column: LinearLayout, v: EntryView) {
        focusRow = null
        v.focusNote?.let { column.addView(ui.note(it), margins()) }
        v.messagesNote?.let { column.addView(ui.note(it), margins()) }
        if (v.messages.isEmpty()) column.addView(ui.label("No messages yet.", 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) })
        v.messages.forEach { m ->
            val expanded = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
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
                    if (expanded.visibility == View.VISIBLE) expanded.visibility = View.GONE
                    else {
                        if (expanded.childCount == 0) {
                            val b = BodyView(context, session, m.id, BodyPart.MESSAGE, m.body)
                            expanded.addView(b.view, margins())
                            b.load()
                        }
                        expanded.visibility = View.VISIBLE
                    }
                }
            }
            column.addView(row)
            column.addView(expanded)
            if (m.id == v.focusMessageId) {
                row.setBackgroundColor(ui.container)
                focusRow = row
                row.performClick()
            }
        }
    }

    private fun margins() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4)) }

    private fun renderActions(v: EntryView) {
        actions.removeAllViews()
        actions.addView(ui.button("⏱ Add rule", tonal = true) { onAddRule(v) })
        actions.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        actions.addView(ui.button("Share") { ShareSheet(context, session, v, runCount()).show() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = ui.dp(8) })
        actions.addView(ui.button("Copy") { copy(v) })
    }

    private fun copy(v: EntryView) {
        val text = (if (tab == 0) shown else copyBody()) ?: shown ?: return
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("DTA", text))
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }
}
