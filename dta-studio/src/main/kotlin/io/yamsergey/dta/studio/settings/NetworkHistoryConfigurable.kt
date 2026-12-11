package io.yamsergey.dta.studio.settings

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.present.Units
import io.yamsergey.dta.studio.DtaApplicationService
import io.yamsergey.dta.studio.network.NetworkStorageController
import io.yamsergey.dta.studio.toolwindow.WrappedLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.swing.JComponent
import javax.swing.JPanel
import kotlin.coroutines.CoroutineContext

/**
 * Feature 076 (mockup board 6): Settings › Tools › DTA › Network history. "Keep network history on disk" is the
 * daemon's setting (the same switch as on the Network tab); changes apply at once, as on the Agents page.
 */
class NetworkHistoryConfigurable : Configurable {
    private var scope: CoroutineScope? = null

    override fun getDisplayName() = "Network history"

    override fun createComponent(): JComponent {
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scope = it }
        val service = DtaApplicationService.get().also { it.ensureStarted() }
        val controller = service.storage
        controller.refresh()
        return NetworkHistoryPanel(
            controller.state, s, onKeep = { controller.clearError(); controller.set(it) },
            preview = { controller.deleteAll(confirm = false)?.let(::describe) ?: "nothing" },
            delete = { controller.deleteAll(confirm = true) },
            ask = { text -> Messages.showYesNoDialog(text, "Delete History on Disk", "Delete", "Cancel", Messages.getWarningIcon()) == Messages.YES },
        )
    }

    override fun isModified() = false
    override fun apply() = Unit
    override fun disposeUIResources() {
        scope?.cancel()
        scope = null
    }

    private fun describe(d: io.yamsergey.dta.protocol.network.ArchiveDeleted) =
        "${d.epochs} epochs, ${d.entries} entries, ${d.bodiesFreed} bodies (${Units.bytes(d.bytesFreed)})"
}

/** The page of [NetworkHistoryConfigurable]; its state is the controller's, its actions are given. */
class NetworkHistoryPanel(
    state: StateFlow<NetworkStorageController.State>,
    private val scope: CoroutineScope,
    private val onKeep: (Boolean) -> Unit,
    /** What deleting everything archived would remove, as a sentence. */
    private val preview: suspend () -> String,
    private val delete: suspend () -> Unit,
    /** Asks the developer; true to go on. */
    private val ask: (String) -> Boolean,
    private val ui: CoroutineContext = Dispatchers.Main,
) : JPanel(BorderLayout()), javax.swing.Scrollable {
    override fun getPreferredScrollableViewportSize() = preferredSize
    override fun getScrollableUnitIncrement(r: java.awt.Rectangle?, o: Int, d: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(r: java.awt.Rectangle?, o: Int, d: Int) = JBUI.scale(64)
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
    override fun getPreferredSize(): java.awt.Dimension = super.getPreferredSize().also { it.width = minOf(it.width, JBUI.scale(280)) }

    private val wrapped = mutableListOf<WrappedLabel>()
    private fun help(text: String) = WrappedLabel(text, indent = JBUI.scale(24)).apply { foreground = JBColor.GRAY; font = JBUI.Fonts.smallFont() }.also { wrapped += it }

    internal val keep = JBCheckBox("Keep network history on disk").apply { isEnabled = false }
    private val diskLabel = JBLabel().apply { font = JBUI.Fonts.smallFont() }
    internal val deleteLink = ActionLink("Delete history on disk…") { deleteNow() }.apply { isVisible = false }
    internal val error = JBLabel().apply { foreground = JBColor.RED; isVisible = false; border = JBUI.Borders.emptyLeft(JBUI.scale(24)) }

    /** The "On disk" line as text (the size in the mockup's monospace, shown here as is). */
    internal var diskText: String = ""
        private set

    init {
        val form = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator("Where the history is kept"))
            .addComponent(keep)
            .addComponent(help("Off: the history is kept only while DTA runs. It survives the app's restarts, crashes, reinstalls and new builds, like Preserve log in Chrome DevTools. What DTA writes for it is encrypted with a key that exists only in DTA's memory, so it can't be read once DTA stops, and it is deleted at the next start. On: it is also saved in the DTA home and survives DTA restarts. Turning it on saves what DTA shows now. The same switch is on the Network tab."))
            // The size and the way to remove it, on one line (mockup board 6).
            .addComponent(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, JBUI.scale(10), 0)).apply { border = JBUI.Borders.emptyLeft(JBUI.scale(24) - JBUI.scale(10)); isOpaque = false; add(diskLabel); add(deleteLink) })
            .addComponent(help("History on disk holds values as sent, including tokens, cookies and keys. What agents see is set in Agents."))
            .addComponent(error)
            .panel.apply { border = JBUI.Borders.empty(12) }
        val tracking = object : JPanel(BorderLayout()), javax.swing.Scrollable {
            override fun getPreferredScrollableViewportSize() = preferredSize
            override fun getScrollableUnitIncrement(r: java.awt.Rectangle?, o: Int, d: Int) = JBUI.scale(16)
            override fun getScrollableBlockIncrement(r: java.awt.Rectangle?, o: Int, d: Int) = JBUI.scale(64)
            override fun getScrollableTracksViewportWidth() = true
            override fun getScrollableTracksViewportHeight() = false
        }.apply { add(form, BorderLayout.NORTH) }
        tracking.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent?) {
                val available = tracking.width - form.insets.left - form.insets.right
                if (available > 0) wrapped.forEach { it.wrapTo(available) }
            }
        })
        add(JBScrollPane(tracking).apply { border = JBUI.Borders.empty(); horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER }, BorderLayout.CENTER)
        keep.addActionListener { keep.isEnabled = false; onKeep(keep.isSelected) }
        scope.launch { state.collect { s -> withContext(ui) { show(s) } } }
    }

    internal fun show(state: NetworkStorageController.State) {
        val status = state.status
        if (status != null) {
            keep.isSelected = status.keepOnDisk
            keep.isEnabled = state.watching && !state.busy
            val d = status.onDisk
            diskText = if (d.exists) "On disk: ${Units.bytes(d.bytes)}" + (d.newestMs?.let { ", saved before ${FORMAT.format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()))}" } ?: "")
            else "Nothing is saved on disk yet."
            diskLabel.text = "<html>" + if (d.exists) diskText.replaceFirst(Units.bytes(d.bytes), "<code>${Units.bytes(d.bytes)}</code>") else diskText
            deleteLink.isVisible = d.exists
        }
        error.text = state.error.orEmpty()
        error.isVisible = state.error != null
    }

    /** Asks what would go, and deletes only on a yes. */
    internal fun deleteNow(): Job = scope.launch {
        val what = preview()
        val yes = withContext(ui) { ask("Delete the network history kept on disk?\n$what\nThis cannot be undone. Live history is not deleted.") }
        if (yes) delete()
    }

    private companion object {
        val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.US)
    }
}
