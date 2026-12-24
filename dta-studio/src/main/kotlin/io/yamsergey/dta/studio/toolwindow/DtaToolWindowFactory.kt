package io.yamsergey.dta.studio.toolwindow

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.content.ContentFactory
import com.intellij.openapi.application.ApplicationManager
import io.yamsergey.dta.studio.DtaApplicationService
import io.yamsergey.dta.studio.DtaProjectService
import io.yamsergey.dta.studio.settings.forwardTimelineSwitch
import io.yamsergey.dta.studio.ui.BannerPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.BoxLayout
import javax.swing.JPanel

/** The DTA tool window (the tool-window contract): context line, whole-view banner, one tab per view. */
class DtaToolWindowFactory : ToolWindowFactory, DumbAware {
    /** Feature 068: one background task at a time for the archiving's wait. */
    private val backgroundWait = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val service = DtaProjectService.get(project)
        val controller = service.context
        val bar = ContextBar(controller)
        val banner = BannerPanel().apply { onAction { DtaApplicationService.get().session.retry() } }
        lateinit var tabs: JBTabbedPane
        // Feature 066: the Network tab's "Network History…" and the history notification open the Daemon tab there.
        var openHistory: () -> Unit = {}
        val daemonPanel = DaemonPanel(controller, service.scope) { scope ->
            service.network.setArchive(scope)
            tabs.selectedIndex = 0
        }
        // Feature 073: who can reach DTA through agents, now.
        val agentServer = io.yamsergey.dta.studio.agents.AgentServerService.get().controller
        val agentsPanel = AgentsTabPanel(
            service.scope,
            io.yamsergey.dta.studio.agents.AgentClientsFeed(DtaApplicationService.get().session.state, service.scope),
            agentServer,
            io.yamsergey.dta.studio.agents.AgentRedactionController(
                { (DtaApplicationService.get().session.state.value as? io.yamsergey.dta.studio.DaemonSession.State.Connected)?.client }, service.scope,
            ),
            ConnectAgentBlock(agentServer, com.intellij.openapi.application.ApplicationManager.getApplication().getService(io.yamsergey.dta.studio.agents.AgentServerSettings::class.java)),
            openSettings = { com.intellij.openapi.options.ShowSettingsUtil.getInstance().showSettingsDialog(project, io.yamsergey.dta.studio.settings.AgentsConfigurable::class.java) },
        )
        val layoutPanel = LayoutPanel(project, service.layout, service.scope, service.selection)
        val scriptPanel = ScriptPanel(project, controller, service.scope, showInNetwork = { q ->
            // Feature 079: the Network tab, filtered by the script (out of an archive scope, as a reveal does).
            service.network.setQuery(q)
            tabs.selectedIndex = 0
        })
        val linksPanel = LinksPanel(project, controller, service.scope)
        // Feature 048: set once the Runtime tab exists.
        var openViewModels: () -> Unit = {}
        val timelinePanel = TimelinePanel(
            service.timeline, service.scope,
            openNetwork = { id ->
                service.network.reveal(id)
                tabs.selectedIndex = 0
            },
            openLayout = { tabs.selectedComponent = layoutPanel },
            openViewModels = { openViewModels() },
            // Feature 080: Turn On is the Settings checkbox itself; the connected app is told by the forward below.
            turnOn = { io.yamsergey.dta.studio.inject.InjectionSettings.get().timeline = true },
            switchOn = io.yamsergey.dta.studio.inject.InjectionSettings.get().timeline,
            // Feature 064: a tap's call opens as Layout's calls do.
            openSource = { source, anchor, onMissing -> io.yamsergey.dta.studio.layout.SourceNavigator(project).open(source, controller.state.value.app, anchor, onMissing) },
        )
        // Feature 027: the app's stores, for the device and app the context line shows.
        val appCall: suspend (String, kotlinx.serialization.json.JsonObject) -> kotlinx.serialization.json.JsonObject = { op, params ->
            val state = controller.state.value
            val client = controller.client ?: error("Not connected to the DTA service.")
            val device = state.device ?: error("Choose a device.")
            val app = state.app ?: error("Choose an app with DTA inside.")
            val result = client.call(op, kotlinx.serialization.json.JsonObject(params + mapOf("device" to kotlinx.serialization.json.JsonPrimitive(device), "app" to kotlinx.serialization.json.JsonPrimitive(app)))).result
            // A list result (network.schema.list) comes wrapped as {"items": [...]}.
            result as? kotlinx.serialization.json.JsonObject ?: kotlinx.serialization.json.JsonObject(mapOf("items" to result))
        }
        val dataPanel = io.yamsergey.dta.studio.data.DataPanel(project, service.scope, call = appCall)
        // Feature 028: what the running process holds.
        val runtimePanel = io.yamsergey.dta.studio.data.RuntimePanel(project, service.scope, call = appCall)
        // D-122: the Runtime tab is read for an app run: the app started again is a new one, with the same device and app chosen.
        val chosenApp = { service.context.state.value.let { it.device to it.app } }
        lateinit var runtimeTab: io.yamsergey.dta.studio.data.FreshTab
        val runtimeRun = io.yamsergey.dta.studio.data.RunFreshness(service.context.appConnections, chosenApp, service.scope) {
            javax.swing.SwingUtilities.invokeLater { runtimeTab.refresh() }
        }
        runtimeTab = io.yamsergey.dta.studio.data.FreshTab(runtimeRun, { tabs.selectedComponent === runtimePanel && runtimePanel.bodyShown }, chosenApp) { runtimePanel.loadSettled() }
        openViewModels = {
            // The tab's own loading is skipped: the panel reads once, for this (again when it was read for an earlier run).
            val st = controller.state.value
            val reload = runtimeRun.stale(st.device, st.app)
            runtimeRun.mark(st.device, st.app)
            tabs.selectedComponent = runtimePanel
            runtimePanel.openViewModels(reload)
        }
        // D-122: the Data tab too is read for an app run.
        lateinit var dataTab: io.yamsergey.dta.studio.data.FreshTab
        val dataRun = io.yamsergey.dta.studio.data.RunFreshness(service.context.appConnections, chosenApp, service.scope) {
            javax.swing.SwingUtilities.invokeLater { dataTab.refresh() }
        }
        dataTab = io.yamsergey.dta.studio.data.FreshTab(dataRun, { tabs.selectedComponent === dataPanel && dataPanel.bodyShown }, chosenApp) { dataPanel.load() }
        // Feature 056: Schemas live in Settings › Tools › DTA, Timeline is a feature switched there; feature 073: Agents is a tab again, its settings there.
        tabs = JBTabbedPane().apply {
            addTab("Network", NetworkPanel(project, service.network, controller, service.scope, openHistory = { openHistory() }, openScript = { tabs.selectedComponent = scriptPanel; scriptPanel.refresh() }, storage = io.yamsergey.dta.studio.DtaApplicationService.get().storage))
            addTab("Data", dataPanel)
            addTab("Runtime", runtimePanel)
            addTab("Links", linksPanel)
            addTab("Layout", layoutPanel)
            addTab("Script", scriptPanel)
            addTab("Agents", agentsPanel)
            addTab("Daemon", daemonPanel)
        }
        openHistory = {
            tabs.selectedComponent = daemonPanel
            daemonPanel.revealHistory()
        }
        service.scope.launch {
            service.network.historyAlerts.collect { alert ->
                withContext(Dispatchers.Main) {
                    com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("DTA history")
                        .createNotification(alert.title, alert.text, com.intellij.notification.NotificationType.WARNING)
                        .addAction(com.intellij.notification.NotificationAction.createSimpleExpiring("Open history") {
                            toolWindow.activate(null)
                            openHistory()
                        })
                        .notify(project)
                }
            }
        }
        // Feature 068: a lasting wait of the archiving is the IDE's background task (as indexing is), not a mark in the tab.
        service.scope.launch {
            service.network.state.collect { s ->
                val wait = s.wait ?: return@collect
                if (backgroundWait.getAndSet(true)) return@collect
                withContext(Dispatchers.Main) {
                    object : com.intellij.openapi.progress.Task.Backgroundable(project, wait.text, false) {
                        override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                            try {
                                while (true) {
                                    val now = service.network.state.value.wait ?: break
                                    indicator.text = now.text
                                    indicator.text2 = now.detail ?: ""
                                    // How far the app is in reading its history is not known: an indeterminate bar.
                                    indicator.isIndeterminate = now.fraction == null
                                    now.fraction?.let { indicator.fraction = it }
                                    Thread.sleep(200)
                                }
                            } finally {
                                backgroundWait.set(false)
                            }
                        }
                    }.queue()
                }
            }
        }
        val settings = io.yamsergey.dta.studio.inject.InjectionSettings.get()
        // Feature 080: the tab is always there, after Network; off, it shows how to turn it on.
        fun showTimeline(on: Boolean) {
            if (tabs.indexOfComponent(timelinePanel) < 0) tabs.insertTab("Timeline", null, timelinePanel, null, 1)
            timelinePanel.showSwitch(on)
            service.timeline.setEnabled(on)
        }
        showTimeline(settings.timeline)
        // A layout is a snapshot: captured only while its tab is the one shown.
        tabs.addChangeListener {
            service.layout.setActive(tabs.selectedComponent === layoutPanel)
            service.timeline.setActive(tabs.selectedComponent === timelinePanel)
            runtimeTab.refresh()
            dataTab.refresh()
            // Script is refreshed when shown and after its actions; Links while shown.
            if (tabs.selectedComponent === linksPanel) linksPanel.show(controller.state.value) else linksPanel.stopRefreshing()
            if (tabs.selectedComponent === scriptPanel) scriptPanel.show(controller.state.value)
            // The Daemon tab's counts move with the app: read while shown.
            if (tabs.selectedComponent === daemonPanel) daemonPanel.show(controller.state.value) else daemonPanel.stopRefreshing()
        }
        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(banner)
        }
        val root = JPanel(BorderLayout()).apply {
            add(top, BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
        }
        // Feature 043: the title bar carries the mascot and the device and app instead of the name, one row less.
        // Before addContent: the platform reads this on each title update and adding content is one, so one always comes after it.
        toolWindow.component.putClientProperty(com.intellij.openapi.wm.impl.content.ToolWindowContentUi.HIDE_ID_LABEL, "true")
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(root, "", false))
        // The injection switch, also in Settings › Tools › DTA (FR-021).
        // Feature 056: the gear opens Settings › Tools › DTA.
        toolWindow.setTitleActions(listOf(io.yamsergey.dta.studio.settings.OpenDtaSettingsAction(), io.yamsergey.dta.studio.inject.ToggleInjectionAction()))
        (toolWindow as? com.intellij.openapi.wm.ex.ToolWindowEx)?.setTabActions(HeaderBar(bar))
        // Room left beside the mascot and the title actions (the checkbox, options, hide).
        // D-108: the room is what the header leaves before its own actions (measured), the constant only until it is laid out.
        var lastRoom = -1
        val refit = { force: Boolean ->
            val room = HeaderRoom.available(bar) ?: (toolWindow.component.width - com.intellij.util.ui.JBUI.scale(TITLE_RESERVED))
            if (force || room != lastRoom) { lastRoom = room; bar.fit(room) }
        }
        bar.onChanged = { refit(true) }
        toolWindow.component.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent?) = refit(false)
        })
        bar.addHierarchyBoundsListener(object : java.awt.event.HierarchyBoundsAdapter() {
            override fun ancestorResized(e: java.awt.event.HierarchyEvent?) = refit(false)
            override fun ancestorMoved(e: java.awt.event.HierarchyEvent?) = refit(false)
        })

        // Feature 056: the tab follows the switch; the connected app is told, so it records (or not) from its next start.
        service.scope.launch {
            settings.timelineFlow.collect { on -> withContext(Dispatchers.Main) { showTimeline(on) } }
        }
        service.scope.forwardTimelineSwitch(controller.state, settings.timelineFlow) { device, app, on ->
            val client = controller.client ?: return@forwardTimelineSwitch
            client.call("timeline.enabled", kotlinx.serialization.json.buildJsonObject {
                put("device", kotlinx.serialization.json.JsonPrimitive(device)); put("app", kotlinx.serialization.json.JsonPrimitive(app)); put("set", kotlinx.serialization.json.JsonPrimitive(if (on) "on" else "off"))
            })
        }
        // Feature 060: the browser switches, told to the connected app (it keeps them; DTA follows them).
        service.scope.launch {
            combine(controller.state, settings.browsersFlow) { st, b -> Triple(st.device, st.app.takeIf { st.connection == io.yamsergey.dta.present.context.Connection.CONNECTED }, b) }
                .distinctUntilChanged()
                .collect { (device, app, b) ->
                    val client = controller.client ?: return@collect
                    if (device == null || app == null) return@collect
                    listOf(if (b.webview) "webview-on" else "webview-off", if (b.customTabs) "tabs-on" else "tabs-off").forEach { set ->
                        runCatching {
                            client.call("web.capture", kotlinx.serialization.json.buildJsonObject {
                                put("device", kotlinx.serialization.json.JsonPrimitive(device)); put("app", kotlinx.serialization.json.JsonPrimitive(app)); put("set", kotlinx.serialization.json.JsonPrimitive(set))
                            })
                        }.onFailure { com.intellij.openapi.diagnostic.logger<DtaToolWindowFactory>().info("browser switch $set not sent to $app: ${it.message}") }
                    }
                }
        }
        service.scope.launch {
            controller.state.collect { state ->
                withContext(Dispatchers.Main) {
                    bar.show(state)
                    timelinePanel.showConnected(state.connection == io.yamsergey.dta.present.context.Connection.CONNECTED)
                    banner.show(state.banner)
                    daemonPanel.refresh(state)
                    // Feature 075: an app without DTA has no stores and no runtime to read: one empty state each.
                    val noRuntime = io.yamsergey.dta.studio.ui.Unavailable.reason(state, io.yamsergey.dta.studio.ui.Unavailable.OBJECTS, comes = "objects")
                    val noStores = io.yamsergey.dta.studio.ui.Unavailable.reason(state, io.yamsergey.dta.studio.ui.Unavailable.STORES, comes = "data")
                    val hint = io.yamsergey.dta.studio.ui.Unavailable.hint(state)
                    runtimePanel.showUnavailable(noRuntime, hint)
                    dataPanel.showUnavailable(noStores, hint)
                    runtimeTab.refresh(available = noRuntime == null)
                    dataTab.refresh(available = noStores == null)
                    when (tabs.selectedComponent) {
                        scriptPanel -> scriptPanel.show(state)
                        linksPanel -> linksPanel.show(state)
                    }
                }
            }
        }
    }
}

private const val TITLE_RESERVED = 140

/** The title bar's mascot and context line (feature 043). */
private class HeaderBar(private val bar: ContextBar) : com.intellij.openapi.actionSystem.AnAction(), com.intellij.openapi.actionSystem.ex.CustomComponentAction, DumbAware {
    override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) = Unit
    override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
    override fun createCustomComponent(presentation: com.intellij.openapi.actionSystem.Presentation, place: String): javax.swing.JComponent =
        JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, com.intellij.util.ui.JBUI.scale(4), 0)).apply {
            isOpaque = false
            add(com.intellij.ui.components.JBLabel(com.intellij.openapi.util.IconLoader.getIcon("/icons/mascot-16.svg", HeaderBar::class.java.classLoader)))
            bar.isOpaque = false
            add(bar)
        }
}
