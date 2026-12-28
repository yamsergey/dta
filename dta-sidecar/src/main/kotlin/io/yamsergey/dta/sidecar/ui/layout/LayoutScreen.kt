package io.yamsergey.dta.sidecar.ui.layout

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.bridge.CaptureMeta
import io.yamsergey.dta.sidecar.bridge.CaptureStore
import io.yamsergey.dta.sidecar.bridge.SidecarBridge
import io.yamsergey.dta.sidecar.ui.Frame
import io.yamsergey.dta.sidecar.ui.Ui
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Which of the app's tasks, by the class of their first activity, is the app's own (not the sidecar's); null when none is. */
internal fun appTask(baseClasses: List<String?>): Int? =
    baseClasses.indexOfFirst { it != null && !it.startsWith("io.yamsergey.dta.sidecar.") }.takeIf { it >= 0 }

/** The capture to show when [asked] is wanted: itself, or, when it failed, the latest kept one that did not; null: none. */
internal fun captureToShow(asked: String, kept: List<CaptureMeta>): String? =
    if (kept.none { it.id == asked && it.error != null }) asked else kept.firstOrNull { it.error == null }?.id

/** Over a capture that is not of now (a capture failed, or the app was started again since): whose picture, notes and tree these are. */
internal fun keptHeading(failure: String?, takenAt: String, beforeStart: Boolean = false): String? = "Previous capture, $takenAt:".takeIf { failure != null || beforeStart }

/** When a capture was taken: the time, with the day when it is not [nowMs]'s. */
internal fun captureClock(takenAtMs: Long, nowMs: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
    fun format(pattern: String, ms: Long) = SimpleDateFormat(pattern, Locale.ENGLISH).apply { timeZone = zone }.format(Date(ms))
    val today = format("yyyyMMdd", takenAtMs) == format("yyyyMMdd", nowMs)
    return format(if (today) "HH:mm:ss" else "d MMM HH:mm:ss", takenAtMs)
}

/** Whether a capture is of an app process that is gone: taken before the one running now started. */
internal fun fromBeforeStart(takenAtMs: Long, startedAtMs: Long?): Boolean = startedAtMs != null && takenAtMs < startedAtMs

/**
 * The Layout section (feature 081, US6). The app's screen cannot be captured while the sidecar is in front, so Capture asks the
 * bridge to capture the app when it is on screen, opens the app, and the bridge brings the sidecar back with the capture. Then:
 * the screenshot and the tree, linked both ways, and a sheet with the chosen node's details.
 */
class LayoutScreen(private val context: Context, private val session: SidecarSession, private val widthDp: Int) {
    private class Loaded(val id: String, val model: LayoutModel, val bitmap: android.graphics.Bitmap?, val takenAtMs: Long, val activity: String?, val note: String?, val older: String?, val beforeStart: Boolean)

    /** What a screen built again takes over for the same capture: the chosen node, the open rows and where the tree stood. */
    class Kept(val captureId: String, val tree: LayoutModel.State, val first: Int, val top: Int)

    private val ui = Ui(context)
    private val store = CaptureStore(SidecarBridge.captureDir(context))
    private val frame = FrameLayout(context)
    private var loaded: Loaded? = null
    private var failure: String? = null
    private var capturing = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val wait = CaptureWait(session.appLabel, { ms, task -> main.postDelayed(task, ms); AutoCloseable { main.removeCallbacks(task) } }) {
        if (capturing) { capturing = false; failure = it; render() }
    }
    private var seq = 0
    private var shot: ScreenshotView? = null
    private var info: LinearLayout? = null
    private var list: ListView? = null
    /** Handed in by [load] and not applied yet: the capture is read first. */
    private var pending: Kept? = null

    fun keep(): Kept? = pending ?: loaded?.let {
        Kept(it.id, it.model.state(), list?.firstVisiblePosition ?: 0, list?.getChildAt(0)?.top ?: 0)
    }

    /** The capture on screen, the one that failed included. */
    private var shownId: String? = null

    /** The banner the other tabs have over an app that does not answer (D-420), over the capture or the way to one. */
    private val note = ui.note("").apply { visibility = View.GONE }
    private val column = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(note, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(6)) })
        addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    val view: View get() = column

    fun onStatus(status: io.yamsergey.dta.sidecar.link.LinkStatus) {
        val id = when (status.state) {
            io.yamsergey.dta.sidecar.link.LinkState.PAUSED -> if (status.silent) io.yamsergey.dta.sidecar.R.string.dta_sidecar_note_silent else io.yamsergey.dta.sidecar.R.string.dta_sidecar_note_paused
            else -> null
        }
        note.text = id?.let { context.getString(it, session.appLabel) }.orEmpty()
        note.visibility = if (id == null) View.GONE else View.VISIBLE
    }
    var subtitleListener: ((String) -> Unit)? = null

    init {
        frame.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) = wait.answered()
        })
        render()
    }

    /** The sidecar is in front again: a capture taken meanwhile (from the notification) is the one to show. */
    fun onShown() {
        if (capturing || pending != null) return
        session.worker.execute {
            val newest = store.list().firstOrNull()?.id
            val started = appStartedAtMs()
            session.runOnMain {
                val restarted = loaded?.let { fromBeforeStart(it.takenAtMs, started) != it.beforeStart } == true
                if (!capturing && newest != null && shownId != null && (newest != shownId || restarted)) load()
            }
        }
    }

    /** The newest capture, or the one the bridge just stored. */
    fun load(captureId: String? = null, restore: Kept? = null) {
        pending = restore
        val mine = ++seq
        session.worker.execute {
            val id = captureId ?: store.list().firstOrNull()?.id
            var result = id?.let { read(it) }
            // It failed: the reason, over the latest capture that is kept.
            if (result != null && result.first == null) {
                captureToShow(id!!, store.list())?.takeIf { it != id }?.let { result = read(it).first to result!!.second }
            }
            session.runOnMain {
                if (mine != seq) return@runOnMain
                // Only the capture that was waited for ends the waiting: the newest stored one may load after Capture was asked.
                if (captureId != null) { capturing = false; wait.answered() }
                if (id != null) { loaded = result?.first; failure = result?.second; shownId = id }
                val kept = pending?.takeIf { it.captureId == id }
                pending = null
                if (kept != null) loaded?.model?.restore(kept.tree)
                render()
                if (kept != null) list?.setSelectionFromTop(kept.first, kept.top)
            }
        }
    }

    private fun read(id: String): Pair<Loaded?, String?> {
        val meta = store.meta(id) ?: return null to "The capture is gone."
        meta.error?.let { return null to it }
        val json = store.tree(id) ?: return null to "The capture has no tree."
        return try {
            val capture = DtaJson.decodeFromString(LayoutCapture.serializer(), json)
            val bmp = store.png(id)?.let { BitmapFactory.decodeFile(it.path) }
            Loaded(id, LayoutModel(capture), bmp, meta.takenAtMs, meta.activity, meta.note, olderCapturesNote(store.deleted), fromBeforeStart(meta.takenAtMs, appStartedAtMs())) to null
        } catch (e: Exception) {
            null to "The capture could not be read: ${e.message?.lineSequence()?.first() ?: e.javaClass.simpleName}"
        }
    }

    /** When the app's main process started; null when it is not running. */
    private fun appStartedAtMs(): Long? = io.yamsergey.dta.sidecar.link.AppProcesses(context).startedAtMs(context.packageName)

    /** Brings the app forward to be captured once its screen is shown; the capture then opens here. */
    fun capture() {
        if (capturing) return
        capturing = true
        failure = null
        render()
        wait.begin()
        // Its own thread: a call into a frozen app may not come back, and the sidecar's one worker serves every section.
        kotlin.concurrent.thread(name = "dta-sidecar-capture-ask", isDaemon = true) {
            val error = try {
                context.contentResolver.call(Uri.parse("content://${context.packageName}.dta-sidecar-bridge"), "captureWhenShown", null, null)
                    ?.getString("error")
            } catch (e: Exception) { "The app could not be reached: ${e.message ?: e.javaClass.simpleName}" }
            val launch = launchIntent()
            session.runOnMain {
                // Already given up on: an answer this late opens nothing.
                if (!capturing) return@runOnMain
                when {
                    error != null -> { wait.answered(); capturing = false; failure = error; render() }
                    launch == null -> { wait.answered(); capturing = false; failure = "${session.appLabel} has no screen to open."; render() }
                    else -> try { bringForward(launch) } catch (e: Exception) { wait.answered(); capturing = false; failure = "${session.appLabel} could not be opened: ${e.message ?: e.javaClass.simpleName}"; render() }
                }
            }
        }
    }

    /** The app's task as it was left; the launcher activity only when it has none. */
    private fun bringForward(launch: Intent) {
        val tasks = context.getSystemService(ActivityManager::class.java)?.appTasks.orEmpty()
        val at = appTask(tasks.map { runCatching { it.taskInfo.baseActivity?.className }.getOrNull() })
        if (at != null) tasks[at].moveToFront() else context.startActivity(launch)
    }

    /** The app's own launcher activity (the sidecar's launcher entry is another one). */
    private fun launchIntent(): Intent? {
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
        val target = pm.queryIntentActivities(probe, 0).map { it.activityInfo.name }.firstOrNull { it != SIDECAR_LAUNCHER } ?: return null
        return Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(context.packageName, target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    }

    private fun render() {
        frame.removeAllViews()
        shot = null; info = null; list = null
        val l = loaded
        subtitleListener?.invoke(
            when {
                capturing -> "capturing…"
                l != null -> "captured ${clock(l.takenAtMs)} · ${if (l.model.capture.windows.any { hasCompose(it.root) }) "Compose" else "Views"}"
                else -> "no capture yet"
            },
        )
        if (l == null) { frame.addView(empty()); return }
        frame.addView(captureView(l))
    }

    private fun clock(ms: Long) = captureClock(ms, System.currentTimeMillis())

    private fun hasCompose(n: io.yamsergey.dta.protocol.layout.Node): Boolean = n is io.yamsergey.dta.protocol.layout.ComposeNode || n.children.any(::hasCompose)

    private fun empty(): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24))
        addView(ui.label("▢", 44f, ui.muted).apply { gravity = Gravity.CENTER })
        addView(ui.label("Capture the screen of ${session.appLabel}", 16f, ui.text).apply { gravity = Gravity.CENTER; setPadding(0, ui.dp(8), 0, ui.dp(8)) })
        failure?.let { addView(ui.label(it, 13f, ui.error).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, ui.dp(8)) }) }
        addView(ui.label(
            if (capturing) "Opening ${session.appLabel}… it is captured once its screen is shown, then you come back here."
            else "The sidecar opens ${session.appLabel}, captures the screen once it is shown, and comes back here.",
            13f, ui.muted,
        ).apply { gravity = Gravity.CENTER })
        addView(ui.button(if (capturing) "Capturing…" else "Capture", fill = true) { capture() }.apply { alpha = if (capturing) 0.6f else 1f }, LinearLayout.LayoutParams(ui.dp(160), ui.dp(44)).apply { topMargin = ui.dp(16) })
        addView(ui.label("Or use “Capture screen” on the app's icon or in the notification: it captures what is open now.", 12f, ui.muted).apply { gravity = Gravity.CENTER; setPadding(0, ui.dp(16), 0, 0) })
        if (failure == null) addView(ui.label(context.getString(io.yamsergey.dta.sidecar.R.string.dta_sidecar_computer_line), 12f, ui.muted).apply { gravity = Gravity.CENTER; setPadding(0, ui.dp(16), 0, 0) })
    }

    private fun captureView(l: Loaded): View {
        val model = l.model
        val screenshot = ScreenshotView(context, ui.accent, ui.outline).also { v ->
            shot = v
            v.bitmap = l.bitmap
            v.highlight = model.highlight
            v.onPoint = { x, y -> model.selectAt(x, y); refresh() }
        }
        val treeList = ListView(context).apply {
            divider = null
            adapter = TreeAdapter(model)
            list = this
            setOnItemClickListener { _, _, position, _ -> model.selectRow(position); refresh() }
        }
        val infoBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8))
            background = ui.rounded(ui.surface2, 0)
            isClickable = true
            setOnClickListener { if (model.selected != null) NodeDetailsSheet(context, ui, model).show() }
            info = this
        }
        fillInfo(model)
        val left = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            failure?.let { addView(ui.label(it, 13f, ui.error).apply { setPadding(ui.dp(12), ui.dp(6), ui.dp(12), 0) }) }
            keptHeading(failure, clock(l.takenAtMs), l.beforeStart)?.let { addView(ui.label(it, 12f, ui.muted, bold = true).apply { setPadding(ui.dp(12), ui.dp(8), ui.dp(12), 0) }) }
            (listOfNotNull(l.note) + model.notes).forEach { n -> addView(ui.note(n), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(0)) }) }
            if (model.imageNote != null) addView(ui.note(model.imageNote!!), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4)) })
            if (l.bitmap != null) addView(screenshot, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            listOfNotNull(model.pictureNote, l.older).forEach { n -> addView(ui.label(n, 11.5f, ui.muted).apply { setPadding(ui.dp(12), ui.dp(2), ui.dp(12), ui.dp(2)) }) }
            addView(infoBar, ui.matchWidth())
        }
        val right = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(treeBar(model), ui.matchWidth())
            addView(treeList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        return LinearLayout(context).apply {
            orientation = if (Frame.twoPane(widthDp)) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            if (orientation == LinearLayout.HORIZONTAL) {
                addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                addView(View(context).apply { setBackgroundColor(ui.outline) }, LinearLayout.LayoutParams(ui.dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
                addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            } else {
                addView(left, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 5f))
                addView(right, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 4f))
            }
        }
    }

    private fun treeBar(model: LayoutModel): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ui.dp(4), ui.dp(4), ui.dp(16), ui.dp(4))
        addView(ui.textButton("Expand all") { model.expandAll(); refresh() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(40)))
        addView(ui.textButton("Collapse all") { model.collapseAll(); refresh() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(40)))
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        addView(ui.button("Capture", tonal = true, icon = io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_refresh) { capture() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(40)))
    }

    private fun fillInfo(model: LayoutModel) {
        val bar = info ?: return
        bar.removeAllViews()
        if (model.selected == null) {
            bar.addView(ui.label(if (shot?.bitmap != null) "Touch the screenshot or choose a row." else "Choose a row.", 13f, ui.muted))
            return
        }
        bar.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(ui.label(model.detailsTitle, 14f, ui.text, bold = true, lines = 1))
            addView(ui.label(model.detailsSubtitle, 12f, ui.muted, lines = 1))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(ui.label("Details", 14f, ui.accent, bold = true))
    }

    private fun refresh() {
        val l = loaded ?: return
        shot?.highlight = l.model.highlight
        fillInfo(l.model)
        val lv = list ?: return
        (lv.adapter as? TreeAdapter)?.notifyDataSetChanged()
        l.model.selectedRow?.let { row -> lv.setSelection(l.model.rows.indexOfFirst { it.index == row.index }.coerceAtLeast(0)) }
    }

    private inner class TreeAdapter(private val model: LayoutModel) : BaseAdapter() {
        override fun getCount() = model.rows.size
        override fun getItem(position: Int) = model.rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = model.rows[position]
            val selected = model.selectedRow?.index == row.index
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, ui.dp(12), 0)
                minimumHeight = ui.dp(40)
                // A selected node: the accent container with a 4 dp accent bar at the edge (as in the other lists).
                background = ui.pressable(if (selected) ui.container else 0, 0)
                addView(View(context).apply { setBackgroundColor(if (selected) ui.accent else 0) }, LinearLayout.LayoutParams(ui.dp(4), ui.dp(40)).apply { rightMargin = ui.dp(4 + 14 * minOf(row.depth, 14)) })
                addView(android.widget.ImageView(context).apply {
                    if (row.expandable) {
                        setImageDrawable(ui.icon(if (row.expanded) io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_drop_down else io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_drop_right, ui.muted))
                        scaleType = android.widget.ImageView.ScaleType.CENTER
                        setOnClickListener { model.toggle(position); notifyDataSetChanged() }
                    }
                }, LinearLayout.LayoutParams(ui.dp(32), ui.dp(40)))
                addView(ui.label(row.name, 14f, ui.text, lines = 1), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                if (row.hint.isNotEmpty()) addView(ui.label(row.hint, 12f, ui.string, mono = true, lines = 1).apply { setPadding(ui.dp(8), 0, 0, 0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
        }
    }

    private companion object {
        const val SIDECAR_LAUNCHER = "io.yamsergey.dta.sidecar.ui.Launcher"
    }
}
