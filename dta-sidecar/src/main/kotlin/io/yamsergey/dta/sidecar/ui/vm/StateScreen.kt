package io.yamsergey.dta.sidecar.ui.vm

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.yamsergey.dta.present.network.NodeKind
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui
import io.yamsergey.dta.sidecar.ui.data.EditValueSheet

/** One ViewModel's state in the JSON viewer (Formatted / Tree / Graph, the mode remembered) with the read time and ↻; a pencil on a value that can be set opens [EditValueSheet]. */
class StateScreen(private val context: Context, private val session: SidecarSession, id: String, name: String, twoPane: Boolean, private val onClose: () -> Unit) {
    private val ui = Ui(context)
    private val model = StateModel(session.runtime, id, session.appLabel, measure = io.yamsergey.dta.sidecar.ui.json.GraphText.measure(), settings = session.settings)
    private val vmName = name
    private val refresh = io.yamsergey.dta.sidecar.ui.kit.TopAppBar.Action(io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_refresh, "Read again") { load() }
    // Its own top bar on a phone (the activity's steps aside); beside the list, two lines of text as an entry has.
    private val bar = if (twoPane) null else io.yamsergey.dta.sidecar.ui.kit.TopAppBar(ui)
    private val header = if (twoPane) io.yamsergey.dta.sidecar.ui.kit.PaneHeader(ui, name, action = refresh) else null
    /** A read is drawn once no finger is on the value: rows laid out under it lose their press (D-400). */
    private val held = io.yamsergey.dta.sidecar.ui.network.HeldRedraw()
    private val body = object : FrameLayout(context) {
        override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
            val action = event.actionMasked
            val end = action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL
            return held.touch(action == android.view.MotionEvent.ACTION_DOWN, end, { super.dispatchTouchEvent(event) }, { post(it) })
        }
    }
    private var shown: io.yamsergey.dta.sidecar.ui.json.JsonView? = null
    private val problem = ui.label("", 12.5f, ui.error)
    private var editing: Pair<Edit, EditValueSheet>? = null
    private var position: Pair<Int, Int>? = null

    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        bar?.title(vmName)
        bar?.onBack { onClose() }
        bar?.actions(refresh)
        bar?.let { addView(it.view, ui.matchWidth()) }
        header?.let { addView(it.view, ui.matchWidth()) }
        addView(problem.apply { setPadding(ui.dp(16), ui.dp(6), ui.dp(16), 0) })
        addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    init { model.onChange = { session.runOnMain { held.run { render() } } } }

    fun load() { session.worker.execute { model.load() } }

    /** The edit sheet's value and what was typed in it. */
    class Edit(val path: String, val key: String, val type: String, val current: String, val typed: EditValueSheet.Typed? = null)

    class Kept(val read: StateModel.Kept, val position: Pair<Int, Int>?, val edit: Edit?)

    fun keep(): Kept? = model.keep()?.let { read ->
        Kept(read, shown?.position(), editing?.let { (e, sheet) -> sheet.open()?.let { Edit(e.path, e.key, e.type, e.current, it) } })
    }

    fun closeSheets() { editing?.second?.close() }

    /** The read a screen before this one made, shown as and where it was; on the main thread. */
    fun restore(kept: Kept) {
        position = kept.position
        model.restore(kept.read)
        kept.edit?.let { edit(it.path, it.key, it.type, it.current, it.typed) }
    }

    private fun render() {
        val s = model.state
        bar?.title(vmName, s.readAt)
        header?.title(vmName, s.readAt)
        problem.text = s.error ?: s.needsApp.orEmpty()
        val json = s.json ?: return
        // More of the same read goes into the view that is there.
        shown?.takeIf { s.continues }?.let { return it.update(json, s.reread) }
        body.removeAllViews()
        val view = io.yamsergey.dta.sidecar.ui.json.JsonView(
            context, json, fill = true,
            editable = { n -> n.kind != NodeKind.OBJECT && n.kind != NodeKind.ARRAY && model.whyNotEditable(n.path) == null },
            onEdit = { n -> edit(n.path, n.key, n.kind.name.lowercase(), n.copyValue) },
            onReadMore = { id -> session.worker.execute { model.readMore(id) } },
        )
        shown = view
        body.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        position?.let { view.scrollTo(it); position = null }
    }

    private fun edit(path: String, key: String, type: String, current: String, typed: EditValueSheet.Typed? = null) {
        // A string that is the word null is offered in quotes, so saving it unchanged keeps it.
        val offered = when { type == "null" -> "null"; type == "string" && current == "null" -> "\"null\""; else -> current }
        val sheet = EditValueSheet(context, ui, key, type, offered, restore = typed) { text, done ->
            session.worker.execute {
                val error = try { model.set(path, text); null } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                session.runOnMain { done(error) }
            }
        }
        editing = Edit(path, key, type, current) to sheet
        sheet.show()
    }
}
