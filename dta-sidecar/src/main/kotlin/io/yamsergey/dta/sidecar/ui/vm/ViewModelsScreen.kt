package io.yamsergey.dta.sidecar.ui.vm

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
 * The ViewModels section (feature 081, US5): the live ViewModels by owner screen, the framework's folded; a tap opens one's
 * state ([StateScreen]). Nothing is watched: the list is read when the section is shown and on ↻.
 */
class ViewModelsScreen(private val context: Context, private val session: SidecarSession) {
    private val ui = Ui(context)
    private val model = ViewModelListModel(session.runtime, session.appLabel)
    private val frame = FrameLayout(context)
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var detail: StateScreen? = null

    val view: View get() = frame
    var subtitleListener: ((String) -> Unit)? = null

    init {
        model.onChange = { session.runOnMain { render() } }
        showList()
        render()
    }

    private fun showList() {
        detail = null
        session.onPushed?.invoke(false)
        frame.removeAllViews()
        frame.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(context).apply {
                gravity = Gravity.END
                setPadding(ui.dp(8), ui.dp(4), ui.dp(8), 0)
                addView(ui.iconButton(io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_refresh, "Read again", ui.muted) { load() }, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
            })
            addView(ScrollView(context).apply { addView(column) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    fun onShown(status: LinkStatus) {
        if (status.state == LinkState.CONNECTING) return
        load()
    }

    fun onStatus(status: LinkStatus) = onShown(status)

    fun onBack(): Boolean {
        if (detail == null) return false
        showList()
        return true
    }

    private fun load() { session.worker.execute { model.load() } }

    private fun render() {
        val s = model.state
        column.removeAllViews()
        s.needsApp?.let { column.addView(ui.note(it), margins()) }
        s.error?.let { column.addView(ui.label(it, 13f, ui.error).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8)) }) }
        s.notes.forEach { column.addView(ui.note(it), margins()) }
        s.empty?.let { column.addView(ui.label(it, 13f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12)) }) }
        if (!s.loaded) column.addView(ui.label("Reading…", 14f, ui.muted).apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16)) })
        s.groups.forEach { g ->
            column.addView(ui.label(g.title, 13f, ui.accent, bold = true).apply { setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(4)) })
            g.items.forEach { column.addView(row(it)) }
        }
        s.frameworkLine?.let { line ->
            column.addView(ui.label(line, 14f, ui.accent, bold = true).apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(8)); background = ui.pressable(0, 0); isClickable = true; setOnClickListener { model.toggleFramework() } })
            if (s.showFramework) s.framework.forEach { column.addView(row(it)) }
        }
        subtitleListener?.invoke(if (s.loaded && s.needsApp == null) "${s.groups.sumOf { it.items.size } + s.framework.size} ViewModels" else "")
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

    private fun open(item: ViewModelListModel.Item) {
        val screen = StateScreen(context, session, item.id, item.name) { showList(); render() }
        detail = screen
        session.onPushed?.invoke(true)
        frame.removeAllViews()
        frame.addView(screen.view)
        screen.load()
    }

    private fun margins() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4)) }
}
