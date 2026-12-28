package io.yamsergey.dta.sidecar.ui.vm

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.yamsergey.dta.present.Units
import io.yamsergey.dta.sidecar.R
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.link.LinkState
import io.yamsergey.dta.sidecar.link.LinkStatus
import io.yamsergey.dta.sidecar.ui.DetailStack
import io.yamsergey.dta.sidecar.ui.Frame
import io.yamsergey.dta.sidecar.ui.Ui
import io.yamsergey.dta.sidecar.ui.layOutNow
import io.yamsergey.dta.sidecar.ui.kit.TwoPane

/**
 * The ViewModels section (feature 081, US5): the live ViewModels by owner screen, the framework's folded; a tap opens one's
 * state ([StateScreen]), beside the list from 600 dp. Nothing is watched: the list is read when the section is shown and on ↻.
 */
class ViewModelsScreen(private val context: Context, private val session: SidecarSession, widthDp: Int, restore: Kept? = null) {
    /** What a screen built again takes over: the open ViewModel and whether the framework's are shown. */
    class Kept(val open: ViewModelListModel.Item?, val framework: Boolean, val state: StateScreen.Kept? = null)

    private var opened: ViewModelListModel.Item? = null
    private val ui = Ui(context)
    private val redraw = io.yamsergey.dta.sidecar.ui.Redraw { list.layOutNow() }
    private val model = ViewModelListModel(session.runtime, session.appLabel)
    private val open = DetailStack<StateScreen>(Frame.twoPane(widthDp))
    /** The open ViewModel: beside the list when wide, else the one thing on screen (the list itself with nothing open). */
    private val frame = FrameLayout(context)
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val list = ScrollView(context).apply { addView(column) }

    val view: View = if (open.twoPane) TwoPane.of(context, ui, list, frame) else frame
    var subtitleListener: ((String) -> Unit)? = null

    init {
        model.onChange = { session.runOnMain { render() } }
        show()
        render()
        if (restore?.framework == true) model.toggleFramework()
        restore?.open?.let { open(it, restore.state) }
    }

    fun keep() = Kept(opened, model.state.showFramework, open.current?.keep())

    /** A screen built in this one's place opens the sheets again ([keep]). */
    fun closeSheets() { open.current?.closeSheets() }

    private fun show() {
        frame.removeAllViews()
        val current = open.current
        frame.addView(
            when {
                current != null -> current.view
                open.twoPane -> TwoPane.placeholder(context, ui, context.getString(R.string.dta_sidecar_pick_viewmodel))
                else -> list
            },
        )
        session.onPushed?.invoke(open.coversSection)
    }

    fun onShown(status: LinkStatus) {
        if (status.state == LinkState.CONNECTING) return
        load()
    }

    fun onStatus(status: LinkStatus) = onShown(status)

    fun onBack(): Boolean {
        if (!open.back()) return false
        opened = null
        show()
        render()
        return true
    }

    /** Read the ViewModels again (the top bar's refresh action). */
    fun reload() = load()

    private fun load() { session.worker.execute { model.load() } }

    private fun render() {
        val s = model.state
        redraw.of(listOf(s.shape, open.selected)) { build(s) }
        subtitleListener?.invoke(if (s.loaded && s.needsApp == null) Units.count(s.groups.sumOf { it.items.size } + s.framework.size, "ViewModel") else "")
    }

    private fun build(s: ViewModelListModel.State) {
        column.removeAllViews()
        s.needsApp?.let { column.addView(ui.note(it), margins()) }
        s.error?.let { column.addView(ui.label(it, 13f, ui.error).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }) }
        s.notes.forEach { column.addView(ui.note(it), margins()) }
        s.empty?.let {
            column.addView(ui.label(it, 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12)) })
            column.addView(ui.label(context.getString(R.string.dta_sidecar_computer_line), 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(12)) })
        }
        if (!s.loaded) column.addView(ui.label("Reading…", 14f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16)) })
        s.noneOfItsOwn?.let { column.addView(ui.label(it, 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(4)) }) }
        s.groups.forEach(::addGroup)
        s.frameworkLine?.let { line ->
            column.addView(ui.label(line, 14f, ui.accent, bold = true).apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(8)); background = ui.pressable(0, 0); isClickable = true; setOnClickListener { model.toggleFramework() } })
            if (s.showFramework) s.frameworkGroups.forEach(::addGroup)
        }
    }

    /** The owner screen's name over its ViewModels. */
    private fun addGroup(g: ViewModelListModel.Group) {
        column.addView(ui.label(g.title, 13f, ui.accent, bold = true).apply { setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(4)) })
        g.items.forEach { column.addView(listRow(it)) }
    }

    private fun row(item: ViewModelListModel.Item): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
        minimumHeight = ui.dp(72)
        gravity = Gravity.CENTER_VERTICAL
        background = ui.pressable(0, 0)
        addView(ui.label(item.name, 16f, ui.text))
        if (item.subtitle.isNotEmpty()) addView(ui.label(item.subtitle, 14f, ui.muted, lines = 1))
        setOnClickListener { open(item) }
    }

    private fun open(item: ViewModelListModel.Item, kept: StateScreen.Kept? = null) {
        opened = item
        val screen = StateScreen(context, session, item.id, item.name, open.twoPane) { onBack() }
        open.open(item.id, screen)
        show()
        if (open.twoPane) render()
        if (kept != null) screen.restore(kept) else screen.load()
    }

    private fun listRow(item: ViewModelListModel.Item): View =
        row(item).let { if (open.twoPane) TwoPane.row(context, ui, it, open.selected == item.id) { open(item) } else it }

    private fun margins() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4)) }
}
