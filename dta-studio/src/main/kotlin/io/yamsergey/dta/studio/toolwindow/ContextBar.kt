package io.yamsergey.dta.studio.toolwindow

import com.intellij.openapi.ui.ComboBox
import io.yamsergey.dta.studio.ui.textRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.present.context.ContextState
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.ui.DtaColors
import java.awt.FlowLayout
import java.awt.event.ItemEvent
import javax.swing.JPanel
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

/**
 * The context line (the tool-window contract): device · app · connection, with pickers for
 * choosing. What DTA chose is not marked: the pickers show it. The daemon's version is on the
 * Daemon tab; the run id is for agents, a person reads the time of each request.
 */
class ContextBar(private val controller: ContextController) : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(2))) {
    private val devices = ComboBox<String>()
    private val apps = ComboBox<String>()
    private val connection = JBLabel()
    private val deviceCaption = JBLabel("Device")
    private val appCaption = JBLabel("App")
    private var updating = false
    private var chipText = ""
    private var chipReason: String? = null
    private var chipShort: String? = null
    private var marks: (String) -> String? = { null }
    private val appRenderer = AppComboRenderer { pkg -> marks(pkg) }
    /** What the app combo's package label reads at the width the bar gave it (tests, and the bar's own check). */
    internal fun appShownText(): String = (apps.selectedItem as? String)?.let { appRenderer.shown(it, apps.preferredSize.width - JBUI.scale(COMBO_CHROME)) }.orEmpty()
    internal fun appMarkText(): String = (apps.selectedItem as? String)?.let { appRenderer.markText(it) }.orEmpty()
    /** What the bar's owner does when its contents' widths changed. */
    var onChanged: () -> Unit = {}

    init {
        add(deviceCaption); add(devices)
        add(appCaption); add(apps)
        add(connection)
        devices.renderer = textRenderer<String>("No device") { it }
        // 079: an app Android paused stays listed, with `paused` at its right.
        apps.renderer = appRenderer
        devices.addPopupMenuListener(onOpen { controller.refreshDevices() })
        apps.addPopupMenuListener(onOpen { controller.refreshApps() })
        devices.addItemListener { e -> if (!updating && e.stateChange == ItemEvent.SELECTED) controller.chooseDevice((e.item as String).substringBefore(' ')) }
        apps.addItemListener { e -> if (!updating && e.stateChange == ItemEvent.SELECTED) controller.chooseApp(e.item as String) }
    }

    fun show(state: ContextState) {
        updating = true
        try {
            devices.removeAllItems()
            state.devices.orEmpty().filter { it.state == "online" }.forEach { devices.addItem(listOfNotNull(it.serial, it.model).joinToString(" ")) }
            devices.selectedIndex = state.devices.orEmpty().filter { it.state == "online" }.indexOfFirst { it.serial == state.device }
            apps.removeAllItems()
            state.app?.let { apps.addItem(it) }
            apps.selectedItem = state.app
        } finally {
            updating = false
        }
        val line = state.connectionLine
        chipText = line?.text ?: ""
        chipReason = line?.reason
        chipShort = line?.short
        marks = state::appMark
        connection.foreground = line?.let { if (it.token == "ink-muted") com.intellij.ui.JBColor.GRAY else DtaColors.of(it.token) }
        // Whole until fit() says the room is short (D-108); the owner's onChanged fits again.
        connection.text = chipText
        connection.toolTipText = ConnectionChipFit.of(chipText, chipReason, 0, 0, 0, 0, Int.MAX_VALUE).tooltip
        onChanged()
        revalidate()
        repaint()
    }

    /**
     * Feature 043: the bar lives in the title bar now, which does not wrap: in a narrow window the
     * two combos give up width so the connection state stays visible.
     */
    fun fit(available: Int) {
        val gap = JBUI.scale(8)
        // 075 rule 7: the words "Device" and "App" go first, then the combos shrink; D-108: only below their floor is the state its dot alone (the tooltip has it whole).
        connection.text = chipText
        val fm = connection.getFontMetrics(connection.font)
        val shown = ConnectionChipFit.of(chipText, chipReason, fm.stringWidth(chipText) + gap, fm.stringWidth(chipText.substringBefore(' ')) + gap, 3 * gap, 2 * HeaderFit.MIN_COMBO, available, chipShort, chipShort?.let { fm.stringWidth(it) + gap } ?: 0)
        connection.text = shown.text
        connection.toolTipText = shown.tooltip
        devices.preferredSize = null
        apps.preferredSize = null
        val plan = HeaderFit.plan(
            available = available, device = devices.preferredSize.width, app = naturalApp(),
            connection = connection.preferredSize.width, captions = deviceCaption.preferredSize.width + appCaption.preferredSize.width, gap = gap,
            appNeed = needApp(),
        )
        deviceCaption.isVisible = plan.captions
        appCaption.isVisible = plan.captions
        devices.preferredSize = java.awt.Dimension(plan.device, devices.preferredSize.height)
        apps.preferredSize = java.awt.Dimension(plan.app, apps.preferredSize.height)
        revalidate()
    }

    /** What the app combo wants whole: the package, the mark and the combo's own arrow and insets (the combo's cached size may not know the mark yet). */
    private fun naturalApp(): Int {
        val pkg = apps.selectedItem as? String ?: return apps.preferredSize.width
        val fm = apps.getFontMetrics(apps.font)
        return maxOf(apps.preferredSize.width, fm.stringWidth(pkg) + (marks(pkg)?.let { fm.stringWidth(it) + JBUI.scale(8) } ?: 0) + JBUI.scale(COMBO_CHROME))
    }

    /** The least the app combo should show: `…` and the last two segments of the package, its mark and the combo's own arrow and insets. */
    private fun needApp(): Int {
        val pkg = apps.selectedItem as? String ?: return 0
        val fm = apps.getFontMetrics(apps.font)
        val last2 = pkg.split('.').takeLast(2).joinToString(".")
        val mark = marks(pkg)
        return fm.stringWidth("…$last2") + (mark?.let { fm.stringWidth(it) + JBUI.scale(8) } ?: 0) + JBUI.scale(COMBO_CHROME)
    }

    private companion object { const val COMBO_CHROME = 26 }

    private fun onOpen(action: () -> Unit) = object : PopupMenuListener {
        override fun popupMenuWillBecomeVisible(e: PopupMenuEvent?) = action()
        override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent?) = Unit
        override fun popupMenuCanceled(e: PopupMenuEvent?) = Unit
    }
}
