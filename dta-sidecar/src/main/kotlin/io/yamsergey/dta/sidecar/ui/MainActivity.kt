package io.yamsergey.dta.sidecar.ui

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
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
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private val tabs = LinkedHashMap<Section, LinearLayout>()
    private var network: NetworkScreen? = null
    private var data: io.yamsergey.dta.sidecar.ui.data.DataScreen? = null
    private var viewModels: io.yamsergey.dta.sidecar.ui.vm.ViewModelsScreen? = null
    private var layout: io.yamsergey.dta.sidecar.ui.layout.LayoutScreen? = null
    private var layoutLine = "no capture yet"
    private var statusRegistration: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = SidecarSession.get(this)
        keepAlive = io.yamsergey.dta.sidecar.link.KeepAlive(packageName, io.yamsergey.dta.sidecar.link.AppProcesses(this), io.yamsergey.dta.sidecar.link.KeepAliveBinding(this))
        night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        ui = Ui(this)
        section = Section.of(savedInstanceState?.getString(STATE_SECTION)) ?: Section.of(intent?.getStringExtra(EXTRA_SCREEN)) ?: Section.NETWORK
        setContentView(build())
        show(section)
        if (intent?.getStringExtra(EXTRA_SCREEN) == "rules") network?.openRules()
    }

    override fun onStart() {
        super.onStart()
        keepAlive.onStart()
    }

    override fun onStop() {
        super.onStop()
        keepAlive.onStop()
    }

    override fun onResume() {
        super.onResume()
        statusRegistration = session.onStatus(::statusChanged)
        session.link.screenShown()
        statusChanged(session.link.status)
        network?.onShown(session.link.status)
        data?.onShown(session.link.status)
        viewModels?.onShown(session.link.status)
    }

    override fun onPause() {
        super.onPause()
        statusRegistration?.close()
        statusRegistration = null
        session.link.screenHidden()
        network?.onHidden()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Section.of(intent.getStringExtra(EXTRA_SCREEN))?.let(::show)
        if (intent.getStringExtra(EXTRA_SCREEN) == "rules") network?.openRules()
    }

    @Deprecated("Back closes an open entry first.")
    override fun onBackPressed() {
        if (closeSettings()) return
        if (network?.onBack() == true || data?.onBack() == true || viewModels?.onBack() == true) return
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
        network?.onHidden()
        network = null
        data = null
        viewModels = null
        layout = null
        show(section)
        network?.onShown(session.link.status)
    }

    private fun build(): View {
        // Android 15 draws apps edge to edge: the bars keep clear of the status bar and the gesture bar.
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.dta_sidecar_background))
            fitsSystemWindows = true
        }
        root.addView(topBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(divider())
        root.addView(bottomBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return root
    }

    private fun topBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(color(R.color.dta_sidecar_background))
        setPadding(dp(16), dp(10), dp(8), dp(8))
        title = ui.label("", 18f, ui.text, bold = true)
        subtitle = ui.label("", 12f, ui.muted)
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(title)
            addView(subtitle)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(ui.label("⚙", 20f, ui.muted).apply {
            gravity = Gravity.CENTER
            contentDescription = "Settings"
            isClickable = true
            setOnClickListener { openSettings() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
    }

    private var settingsOpen = false

    private fun openSettings() {
        if (settingsOpen) return
        settingsOpen = true
        network?.onHidden()
        content.removeAllViews()
        content.addView(io.yamsergey.dta.sidecar.ui.settings.SettingsScreen(this, session).view)
        title.text = getString(R.string.dta_sidecar_top_title, session.appLabel, "Settings")
        subtitle.text = "notification · sharing · your computer"
    }

    private fun closeSettings(): Boolean {
        if (!settingsOpen) return false
        settingsOpen = false
        show(section)
        return true
    }

    private fun bottomBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(color(R.color.dta_sidecar_bar))
        Section.entries.forEach { s ->
            val tab = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(8))
                isClickable = true
                contentDescription = getString(s.title)
                setOnClickListener { show(s) }
                addView(ImageView(context).apply { setImageResource(s.icon) }, LinearLayout.LayoutParams(dp(24), dp(24)))
                addView(TextView(context).apply { setText(s.title); textSize = 12f; gravity = Gravity.CENTER })
            }
            tabs[s] = tab
            addView(tab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun show(s: Section) {
        settingsOpen = false
        if (s != section) { network?.onHidden(); network = null; data = null; viewModels = null; layout = null }
        section = s
        tabs.forEach { (key, tab) ->
            val color = color(if (key == s) R.color.dta_sidecar_accent else R.color.dta_sidecar_text_muted)
            tab.getChildAt(0).let { (it as ImageView).setColorFilter(color) }
            (tab.getChildAt(1) as TextView).setTextColor(color)
            tab.isSelected = key == s
        }
        content.removeAllViews()
        val widthDp = (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt()
        if (s == Section.NETWORK) {
            val screen = NetworkScreen(this, session, widthDp)
            screen.subtitleListener = { state -> renderTop(session.link.status, state) }
            network = screen
            content.addView(screen.view)
            screen.renderNote(session.link.status)
            if (lifecycleStarted()) screen.onShown(session.link.status)
        } else if (s == Section.DATA) {
            val screen = io.yamsergey.dta.sidecar.ui.data.DataScreen(this, session, widthDp)
            screen.subtitleListener = { count -> dataCount = count; renderTop(session.link.status, null) }
            data = screen
            content.addView(screen.view)
            if (lifecycleStarted()) screen.onShown(session.link.status)
        } else if (s == Section.VIEWMODELS) {
            val screen = io.yamsergey.dta.sidecar.ui.vm.ViewModelsScreen(this, session)
            screen.subtitleListener = { count -> dataCount = count; renderTop(session.link.status, null) }
            viewModels = screen
            content.addView(screen.view)
            if (lifecycleStarted()) screen.onShown(session.link.status)
        } else {
            val screen = io.yamsergey.dta.sidecar.ui.layout.LayoutScreen(this, session, widthDp)
            screen.subtitleListener = { line -> layoutLine = line; renderTop(session.link.status, null) }
            layout = screen
            content.addView(screen.view)
            screen.load(intent?.getStringExtra(EXTRA_CAPTURE)?.also { intent.removeExtra(EXTRA_CAPTURE) })
        }
        renderTop(session.link.status, network?.model?.state)
    }

    private var dataCount = ""

    private fun lifecycleStarted() = statusRegistration != null

    private fun statusChanged(status: LinkStatus) {
        keepAlive.refresh()
        renderTop(status, network?.model?.state)
        network?.onStatus(status)
        data?.onStatus(status)
        viewModels?.onStatus(status)
    }

    private fun renderTop(status: LinkStatus, list: NetworkListModel.State?) {
        if (settingsOpen) return
        title.text = getString(R.string.dta_sidecar_top_title, session.appLabel, getString(section.title))
        val count = list?.headline ?: "0 requests"
        if (section == Section.LAYOUT) { subtitle.text = layoutLine; return }
        subtitle.text = when (status.state) {
            LinkState.CONNECTING -> getString(R.string.dta_sidecar_state_connecting)
            LinkState.RUNNING -> getString(R.string.dta_sidecar_state_running, when (section) { Section.NETWORK -> count; Section.DATA, Section.VIEWMODELS -> dataCount.ifEmpty { "connected" }; else -> "connected" })
            LinkState.NOT_RUNNING -> if (section == Section.DATA || section == Section.VIEWMODELS) "○ not running" + if (section == Section.DATA) " · ${dataCount.ifEmpty { "from files" }}" else "" else getString(R.string.dta_sidecar_state_not_running, count.removeSuffix(" requests").removeSuffix(" request"))
            LinkState.PAUSED -> getString(R.string.dta_sidecar_state_paused)
            LinkState.INCOMPATIBLE -> getString(R.string.dta_sidecar_state_incompatible)
        }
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
