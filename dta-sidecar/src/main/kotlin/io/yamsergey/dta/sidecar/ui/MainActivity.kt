package io.yamsergey.dta.sidecar.ui

import android.app.Activity
import android.content.res.Configuration
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.yamsergey.dta.sidecar.R
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.link.LinkState
import io.yamsergey.dta.sidecar.link.LinkStatus
import io.yamsergey.dta.sidecar.ui.network.NetworkListModel
import io.yamsergey.dta.sidecar.ui.network.NetworkScreen

/**
 * The sidecar's one activity (feature 081): a top bar with the app's name and where the link stands, the section's
 * content, and the bottom bar Network · Data · ViewModels · Layout. Platform views only. From [Frame.TWO_PANE_DP] wide
 * the content is a list pane and a detail pane side by side. Sections other than Network come in later steps.
 */
class MainActivity : Activity() {
    private var section = Section.NETWORK
    private var night = 0
    private lateinit var keepAlive: io.yamsergey.dta.sidecar.link.KeepAlive
    private lateinit var content: FrameLayout
    private lateinit var session: SidecarSession
    private lateinit var ui: Ui
    private lateinit var bar: io.yamsergey.dta.sidecar.ui.kit.TopAppBar
    private lateinit var nav: io.yamsergey.dta.sidecar.ui.kit.NavBar
    /** A new run of the app, and its other processes ([Notices]): under the top bar, hidden with it. */
    private lateinit var notices: android.widget.TextView
    private var pushed = false
    private var title = ""
    private var subtitleText = ""
    private var network: NetworkScreen? = null
    /** The Network list's query, chips and rows as they were last left for another section. */
    private var networkList: NetworkScreen.Kept? = null
    private var data: io.yamsergey.dta.sidecar.ui.data.DataScreen? = null
    private var viewModels: io.yamsergey.dta.sidecar.ui.vm.ViewModelsScreen? = null
    private var layout: io.yamsergey.dta.sidecar.ui.layout.LayoutScreen? = null
    private var layoutLine = "no capture yet"
    private var statusRegistration: AutoCloseable? = null
    private var answerRegistration: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        io.yamsergey.dta.sidecar.CrashLog.install(this)
        session = SidecarSession.get(this)
        keepAlive = io.yamsergey.dta.sidecar.link.KeepAlive(io.yamsergey.dta.sidecar.link.KeepAliveBinding(this), onDied = { session.stale.appGone(dead = it) }, frozen = { session.processes.frozen(packageName) }) { session.processes.pidOf(packageName) }
        night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        ui = Ui(this)
        section = Section.of(savedInstanceState?.getString(STATE_SECTION)) ?: Section.of(intent?.getStringExtra(EXTRA_SCREEN)) ?: Section.NETWORK
        setContentView(build())
        registerBack()
        // After a recreate (day and night) the section's screen goes on where it was.
        @Suppress("DEPRECATION")
        val retained = lastNonConfigurationInstance as? Retained
        networkList = retained?.networkList
        show(section, retained?.screen)
        openAgain(lastNonConfigurationInstance)
        // The intent's ask is for the first screen only; after a recreate the kept state says whether Rules is open.
        if (savedInstanceState == null && intent?.getStringExtra(EXTRA_SCREEN) == "rules") network?.openRules()
        val fromRecents = ((intent?.flags ?: 0) and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (asksForCapture(intent?.getStringExtra(EXTRA_SCREEN), savedInstanceState != null, fromRecents)) layout?.capture()
    }

    @Deprecated("The platform's way to keep an object across recreate(); no AndroidX ViewModel here.")
    override fun onRetainNonConfigurationInstance(): Any? = Retained(keep(), networkList).also { io.yamsergey.dta.sidecar.ui.kit.OpenDialogs.stash() }

    /** What an activity built again takes over: the shown section's screen, and the Network list left behind. */
    private class Retained(val screen: Any?, val networkList: NetworkScreen.Kept?)

    /** What is open in the section's screen, for the screen built after it. */
    private fun keep(): Any? = network?.keep() ?: data?.keep() ?: viewModels?.keep() ?: layout?.keep()

    override fun onStart() {
        super.onStart()
        session.runs.onStart()
        keepAlive.onStart()
        if (backCallback == null) registerBack()
    }

    override fun onStop() {
        super.onStop()
        keepAlive.onStop()
        session.runs.onStop()
    }

    override fun onResume() {
        super.onResume()
        statusRegistration = session.onStatus(::statusChanged)
        answerRegistration = session.onAnswer { keepAlive.answered() }
        session.link.screenShown()
        statusChanged(session.link.status)
        network?.onShown(session.link.status)
        data?.onShown(session.link.status)
        viewModels?.onShown(session.link.status)
        layout?.onShown()
    }

    override fun onPause() {
        super.onPause()
        statusRegistration?.close()
        answerRegistration?.close()
        answerRegistration = null
        statusRegistration = null
        session.link.screenHidden()
        network?.onHidden()
    }

    override fun onDestroy() {
        network?.closeSheet()
        io.yamsergey.dta.sidecar.ui.kit.OpenDialogs.closeAll()
        super.onDestroy()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A shortcut or a notification action opens its own screen: nothing stays over it (a bottom-bar tap keeps it).
        Section.of(intent.getStringExtra(EXTRA_SCREEN))?.let {
            io.yamsergey.dta.sidecar.ui.kit.OpenDialogs.closeAll()
            show(it, asked = true)
        }
        if (intent.getStringExtra(EXTRA_SCREEN) == "rules") network?.openRules()
        if (asksForCapture(intent.getStringExtra(EXTRA_SCREEN), restored = false, fromRecents = false)) layout?.capture()
    }

    /**
     * Back closes what is open first (settings, the rules, an entry, a table, a ViewModel's state), then leaves. Apps that target Android 16
     * get predictive back and the system no longer calls onBackPressed(): from API 33 the activity registers its own callback.
     */
    private fun handleBack(): Boolean {
        if (closeSettings()) return true
        return network?.onBack() == true || data?.onBack() == true || viewModels?.onBack() == true
    }

    private var backCallback: Any? = null

    private fun registerBack() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val callback = android.window.OnBackInvokedCallback { if (!handleBack()) leave() }
        onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        backCallback = callback
    }

    /** Nothing left to close: what Back does in any app (the task goes back, or the activity finishes). */
    private fun leave() {
        if (android.os.Build.VERSION.SDK_INT >= 33) (backCallback as? android.window.OnBackInvokedCallback)?.let(onBackInvokedDispatcher::unregisterOnBackInvokedCallback)
        backCallback = null
        if (!moveTaskToBack(false)) finish()
    }

    @Deprecated("Android 13+ uses the OnBackInvokedCallback registered in onCreate; this serves older Android.")
    override fun onBackPressed() {
        if (handleBack()) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SECTION, section.screen)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Day and night: the window, the bars and every view took their colours when they were made; start over with the other resources.
        if (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK != night) { recreate(); return }
        ui = Ui(this)
        val kept = keep()
        io.yamsergey.dta.sidecar.ui.kit.OpenDialogs.stash()
        network?.onHidden()
        network?.closeSheet()
        data?.closeSheets()
        viewModels?.closeSheets()
        network = null
        data = null
        viewModels = null
        layout = null
        show(section, kept)
        network?.onShown(session.link.status)
        openAgain(kept)
    }

    /** The sheets closed for this rebuild, over the new screen; over a row's sheet that is still being read, that sheet opens them. */
    private fun openAgain(kept: Any?) {
        if ((kept as? io.yamsergey.dta.sidecar.ui.data.DataScreen.Kept)?.sheet !is io.yamsergey.dta.sidecar.ui.data.RowSheet.Kept) {
            io.yamsergey.dta.sidecar.ui.kit.OpenDialogs.openAgain(this)
        }
    }

    private fun build(): View {
        // Android 15 draws apps edge to edge: the bars keep clear of the status bar and the gesture bar.
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.dta_sidecar_background))
            fitsSystemWindows = true
        }
        bar = io.yamsergey.dta.sidecar.ui.kit.TopAppBar(ui)
        bar.actions(io.yamsergey.dta.sidecar.ui.kit.TopAppBar.Action(R.drawable.dta_sidecar_ic_settings, "Settings") { openSettings() })
        root.addView(bar.view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        notices = ui.note("").apply {
            visibility = View.GONE
            setOnClickListener { session.runs.dismiss(); renderNotices() }
        }
        root.addView(notices, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(16), dp(4), dp(16), dp(8)) })
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        nav = io.yamsergey.dta.sidecar.ui.kit.NavBar(ui, Section.entries.map { io.yamsergey.dta.sidecar.ui.kit.NavBar.Item(it.icon, getString(it.title)) }) { show(Section.entries[it]) }
        root.addView(nav.view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // A screen pushed over a section (an entry, the rules, a table) brings its own top bar: this one steps aside.
        // At once, not posted: posted, the list behind is laid out once more without the bar, and a list at its end moves.
        session.onPushed = { on -> bar.view.visibility = if (on) View.GONE else View.VISIBLE; pushed = on; renderNotices() }
        return root
    }

    private var settingsOpen = false

    private fun openSettings() {
        if (settingsOpen) return
        settingsOpen = true
        network?.onHidden()
        content.removeAllViews()
        // The count under the title is the section's own: none until this one has read.
        dataCount = ""
        content.addView(io.yamsergey.dta.sidecar.ui.settings.SettingsScreen(this, session).view)
        bar.view.visibility = View.VISIBLE
        bar.title("Settings")
        bar.onBack { closeSettings() }
        bar.actions()
        nav.select(-1)
        renderNotices()
    }

    private fun closeSettings(): Boolean {
        if (!settingsOpen) return false
        settingsOpen = false
        bar.onBack(null)
        bar.actions(io.yamsergey.dta.sidecar.ui.kit.TopAppBar.Action(R.drawable.dta_sidecar_ic_settings, "Settings") { openSettings() })
        show(section)
        return true
    }

    private fun show(s: Section, kept: Any? = null, asked: Boolean = false) {
        if (settingsOpen) {
            settingsOpen = false
            bar.onBack(null)
            bar.actions(io.yamsergey.dta.sidecar.ui.kit.TopAppBar.Action(R.drawable.dta_sidecar_ic_settings, "Settings") { openSettings() })
        }
        // The same section built again (back from Settings, its bar item tapped again) goes on where it was.
        val carried = kept ?: keep().takeIf { s == section }.let { if (asked) atTop(it) else it } ?: networkList.takeIf { s == Section.NETWORK }
        network?.keep()?.let { networkList = it.listOnly() }
        network?.onHidden()
        network?.closeSheet()
        network = null
        data = null
        viewModels = null
        layout = null
        section = s
        bar.actions(io.yamsergey.dta.sidecar.ui.kit.TopAppBar.Action(R.drawable.dta_sidecar_ic_settings, "Settings") { openSettings() })
        nav.select(Section.entries.indexOf(s))
        session.onPushed?.invoke(false)
        content.removeAllViews()
        val widthDp = (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt()
        if (s == Section.NETWORK) {
            val screen = NetworkScreen(this, session, widthDp, carried as? NetworkScreen.Kept)
            screen.subtitleListener = { state -> renderTop(session.link.status, state) }
            // The rules bar shows only while a rule is on; this is the way to Rules without one.
            bar.actions(
                io.yamsergey.dta.sidecar.ui.kit.TopAppBar.Action(R.drawable.dta_sidecar_ic_schedule, "Rules") { screen.openRules() },
                io.yamsergey.dta.sidecar.ui.kit.TopAppBar.Action(R.drawable.dta_sidecar_ic_settings, "Settings") { openSettings() })
            network = screen
            content.addView(screen.view)
            screen.renderNote(session.link.status)
            if (lifecycleStarted()) screen.onShown(session.link.status)
        } else if (s == Section.DATA) {
            val screen = io.yamsergey.dta.sidecar.ui.data.DataScreen(this, session, widthDp, carried as? io.yamsergey.dta.sidecar.ui.data.DataScreen.Kept)
            screen.subtitleListener = { count -> dataCount = count; renderTop(session.link.status, null) }
            data = screen
            content.addView(screen.view)
            if (lifecycleStarted()) screen.onShown(session.link.status)
        } else if (s == Section.VIEWMODELS) {
            val screen = io.yamsergey.dta.sidecar.ui.vm.ViewModelsScreen(this, session, widthDp, carried as? io.yamsergey.dta.sidecar.ui.vm.ViewModelsScreen.Kept)
            screen.subtitleListener = { count -> dataCount = count; renderTop(session.link.status, null) }
            bar.actions(
                io.yamsergey.dta.sidecar.ui.kit.TopAppBar.Action(R.drawable.dta_sidecar_ic_refresh, "Read again") { screen.reload() },
                io.yamsergey.dta.sidecar.ui.kit.TopAppBar.Action(R.drawable.dta_sidecar_ic_settings, "Settings") { openSettings() })
            viewModels = screen
            content.addView(screen.view)
            if (lifecycleStarted()) screen.onShown(session.link.status)
        } else {
            val screen = io.yamsergey.dta.sidecar.ui.layout.LayoutScreen(this, session, widthDp)
            screen.subtitleListener = { line -> layoutLine = line; renderTop(session.link.status, null) }
            layout = screen
            content.addView(screen.view)
            screen.onStatus(session.link.status)
            screen.load(intent?.getStringExtra(EXTRA_CAPTURE)?.also { intent.removeExtra(EXTRA_CAPTURE) }, carried as? io.yamsergey.dta.sidecar.ui.layout.LayoutScreen.Kept)
        }
        renderTop(session.link.status, network?.model?.state)
        renderNotices()
    }

    private fun renderNotices() {
        val lines = ArrayList<String>()
        if (session.runs.changed) lines += getString(R.string.dta_sidecar_note_run_changed, session.appLabel)
        if (Notices.fromMainProcess(section)) {
            val others = Notices.otherProcesses(packageName, session.processes.running())
            if (others.isNotEmpty()) lines += getString(R.string.dta_sidecar_note_other_processes, session.appLabel, others.joinToString(", "))
        }
        notices.text = lines.joinToString("\n") + if (session.runs.changed) "  ✕" else ""
        // Only the run's line can be put away: a tap on the note does it.
        notices.isClickable = session.runs.changed
        notices.visibility = if (lines.isEmpty() || settingsOpen || pushed) View.GONE else View.VISIBLE
    }

    private var dataCount = ""

    private fun lifecycleStarted() = statusRegistration != null

    private fun statusChanged(status: LinkStatus) {
        if (status.state == LinkState.PAUSED && status.silent) keepAlive.silent()
        keepAlive.refresh()
        if (status.state == LinkState.RUNNING) session.processes.pidOf(packageName)?.let(session.runs::onRunning)
        renderNotices()
        renderTop(status, network?.model?.state)
        network?.onStatus(status)
        data?.onStatus(status)
        viewModels?.onStatus(status)
        layout?.onStatus(status)
    }

    private fun renderTop(status: LinkStatus, list: NetworkListModel.State?) {
        if (settingsOpen) return
        title = getString(R.string.dta_sidecar_top_title, session.appLabel, getString(section.title))
        // D-420: the capture line while the app answers; else what every tab says of the app.
        if (section == Section.LAYOUT && status.state == LinkState.RUNNING) { subtitleText = layoutLine; bar.title(title, subtitleText); return }
        subtitleText = when (status.state) {
            LinkState.CONNECTING -> getString(R.string.dta_sidecar_state_connecting)
            // No number before it is known: the state alone until the first page is read.
            LinkState.RUNNING -> when (section) {
                Section.NETWORK -> list?.headline?.let { getString(R.string.dta_sidecar_state_running, it) } ?: getString(R.string.dta_sidecar_state_running_uncounted)
                Section.DATA, Section.VIEWMODELS -> getString(R.string.dta_sidecar_state_running, dataCount.ifEmpty { "connected" })
                else -> getString(R.string.dta_sidecar_state_running, "connected")
            }
            LinkState.NOT_RUNNING -> if (section == Section.DATA || section == Section.VIEWMODELS) "○ not running" + if (section == Section.DATA) " · ${dataCount.ifEmpty { "from files" }}" else "" else list?.total?.let { getString(R.string.dta_sidecar_state_not_running, it) } ?: getString(R.string.dta_sidecar_state_not_running_uncounted)
            LinkState.PAUSED -> getString(if (status.silent) R.string.dta_sidecar_state_silent else R.string.dta_sidecar_state_paused)
            LinkState.INCOMPATIBLE -> getString(R.string.dta_sidecar_state_incompatible)
        }
        bar.title(title, subtitleText)
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(color(R.color.dta_sidecar_divider))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun color(id: Int) = resources.getColor(id, theme)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_SCREEN = "screen"
        const val EXTRA_CAPTURE = "captureId"
        private const val STATE_SECTION = "section"
    }
}
