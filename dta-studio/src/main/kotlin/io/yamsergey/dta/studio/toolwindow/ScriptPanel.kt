package io.yamsergey.dta.studio.toolwindow

import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.present.context.ContextState
import io.yamsergey.dta.present.script.ScriptView
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.network.ScriptNames
import io.yamsergey.dta.studio.ui.DtaColors
import io.yamsergey.dta.studio.ui.StatementMark
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JPanel

/**
 * The Script view (FR-013): the app's network script — status, counters and what keeps it from
 * applying; install from a file or the current editor; clear; and its log. Refreshed when shown
 * and after every action.
 */
class ScriptPanel(
    private val project: Project,
    private val controller: ContextController,
    private val scope: CoroutineScope,
    /** Feature 079: sets the Network query to this line and shows the Network tab. */
    private val showInNetwork: (String) -> Unit = {},
    /** How often the tab reads again while it is visible (the cadence of the Network tab's script status). */
    private val refreshMs: Long = 5_000,
) : JPanel(BorderLayout()) {
    private val status = JPanel(BorderLayout())
    private val error = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0))
    private val log = JBTextArea(8, 40).apply { isEditable = false; font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, font.size) }
    /** Feature 079: what the active script changed in this run, and its source. */
    private val changes = JPanel(BorderLayout())
    private val sourceBox = JPanel(BorderLayout())
    private var current: ScriptView? = null
    private var sourceShown = ""
    private var sourceKeyShown: String? = null
    private var changesKey: Triple<io.yamsergey.dta.present.script.Changes?, String?, String?>? = null
    private var changesSeq = 0
    private val clear = JButton("Clear")
    private var since = 0L
    private var target: JsonObject? = null

    init {
        val fromFile = JButton("Install from File…").apply { addActionListener { chooseFile() } }
        val fromEditor = JButton("Install Current Editor").apply { addActionListener { currentEditor() } }
        clear.addActionListener { run("network.script.clear") { refresh() } }
        val refresh = JButton("Refresh").apply { addActionListener { refresh() } }
        // The four buttons need about 508 px: the row wraps when the tab is narrower (079).
        val actions = WrappedRow(JBUI.scale(6), JBUI.scale(4)).apply { listOf(fromFile, fromEditor, clear, refresh).forEach(::add) }
        val top = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 12, 2, 12)
            add(actions, BorderLayout.NORTH)
            add(status, BorderLayout.CENTER)
            add(error, BorderLayout.SOUTH)
        }
        val column = Column().apply {
            add(top, BorderLayout.NORTH)
            add(JPanel().apply {
                layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
                border = JBUI.Borders.empty(0, 12, 8, 12)
                listOf(JPanel().apply {
                    // The mock's rule above "Changed in this run".
                    name = "script-divider"
                    preferredSize = java.awt.Dimension(0, 1); maximumSize = java.awt.Dimension(Int.MAX_VALUE, 1)
                    background = JBColor.border(); isOpaque = true
                }, changes, sourceBox, JPanel(BorderLayout()).apply {
                    border = JBUI.Borders.emptyTop(6)
                    add(JBLabel("Log").apply { font = font.deriveFont(java.awt.Font.BOLD) }, BorderLayout.NORTH)
                    add(JBScrollPane(log), BorderLayout.CENTER)
                }).forEach { it.alignmentX = 0f; add(it) }
            }, BorderLayout.CENTER)
        }
        add(JBScrollPane(column, javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        addHierarchyListener { e -> if (e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) shownNow(isShowing) }
    }

    companion object {
        /** The "This run" tooltip: its text wrapped at about 400 px (HTML reads a CSS px as a point: 96/72). */
        fun counterTip(): String = "<html><body style='width: ${400 * 72 / 96}px'>${ScriptView.COUNTERS_TIP.replace("&", "&amp;").replace("<", "&lt;")}</body></html>"

        /** The source box's height for [lines] lines: the lines, a little padding and room for a sideways scrollbar. */
        fun sourceHeight(lines: Int): Int {
            val scheme = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme
            return JBUI.scale((scheme.editorFontSize * scheme.lineSpacing * 1.35f).toInt()) * lines + JBUI.scale(10) + JBUI.scale(14)
        }
    }

    private var ticker: kotlinx.coroutines.Job? = null

    /** The tab is shown or hidden: shown, it reads at once and then every [refreshMs]; hidden, it reads nothing. */
    internal fun shownNow(visible: Boolean) {
        ticker?.cancel()
        ticker = null
        if (!visible) return
        refresh()
        ticker = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(refreshMs)
                withContext(Dispatchers.Main) { refresh() }
            }
        }
    }

    /**
     * The button row. Its height comes from the width the scrolled column gives it now, not from the width it had at the last layout:
     * the column asks for it before it lays the row out, so a wrap that came with a resize would cover the lines under it (079).
     */
    private class WrappedRow(private val hgap: Int, private val vgap: Int) : JPanel(com.intellij.util.ui.WrapLayout(FlowLayout.LEFT, hgap, vgap)) {
        override fun getPreferredSize(): java.awt.Dimension {
            val column = javax.swing.SwingUtilities.getAncestorOfClass(Column::class.java, this)
            // The row sits in the top box (12 px each side): the room is the column's width less those.
            val room = (column?.width ?: 0) - JBUI.scale(24)
            val kids = components.filter { it.isVisible }
            if (room <= 0 || kids.isEmpty()) return super.getPreferredSize()
            // As FlowLayout lays it out: a gap before each button and at the ends, a vertical gap above, between and below the rows.
            val inner = room - insets.left - insets.right - hgap
            var x = 0; var rowH = 0; var height = vgap
            for (k in kids) {
                val d = k.preferredSize
                if (x > 0 && x + d.width > inner) { height += rowH + vgap; x = 0; rowH = 0 }
                x += d.width + hgap; rowH = maxOf(rowH, d.height)
            }
            height += rowH + vgap
            return java.awt.Dimension(room, height + insets.top + insets.bottom)
        }

        override fun getMinimumSize() = java.awt.Dimension(0, preferredSize.height)
    }

    /** The scrolled column follows the viewport's width, so wide rows are cut by their cells, not scrolled. */
    private class Column : JPanel(BorderLayout()), javax.swing.Scrollable {
        override fun getPreferredScrollableViewportSize() = preferredSize
        override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = JBUI.scale(16)
        override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = if (o == javax.swing.SwingConstants.VERTICAL) r.height else r.width
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }

    /** The context changed (device, app, connection): show that app's script. */
    fun show(state: ContextState) {
        val next = if (state.device != null && state.app != null) {
            JsonObject(mapOf("device" to JsonPrimitive(state.device), "app" to JsonPrimitive(state.app)))
        } else {
            null
        }
        if (next != target) {
            target = next
            since = 0
            log.text = ""
        }
        refresh()
    }

    fun refresh() {
        val client = controller.client
        val params = target
        if (client == null || params == null) return render(null, "Choose an app with DTA inside.")
        scope.launch {
            val view = runCatching { ScriptView.from(client.call("network.script.status", params).result.jsonObject) }
            val page = runCatching { ScriptView.log(client.call("network.script.logs", JsonObject(params + ("since" to JsonPrimitive(since)))).result.jsonObject) }.getOrNull()
            withContext(Dispatchers.Main) {
                render(view.getOrNull(), view.exceptionOrNull()?.message)
                page?.let { p ->
                    p.lost?.let { log.append("${it.kind.glyph} ${it.detail}\n") }
                    p.lines.forEach { log.append(it.text + "\n") }
                    since = p.next
                }
            }
        }
    }

    private fun render(view: ScriptView?, problem: String?) {
        status.removeAll()
        val form = FormBuilder.createFormBuilder()
        if (view == null) {
            form.addComponent(JBLabel(problem ?: ""))
        } else {
            form.addComponent(JBLabel(view.headline))
            view.handlers?.let { form.addLabeledComponent("Handlers", JBLabel(it)) }
            view.counters?.let { form.addLabeledComponent("This run", JBLabel(it).apply { foreground = JBColor.GRAY; toolTipText = counterTip() }) }
            view.statements.forEach { s ->
                form.addComponent(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply { add(StatementMark(s)); add(JBLabel(s.detail)) })
            }
        }
        clear.isEnabled = view?.canClear == true
        status.add(form.panel, BorderLayout.CENTER)
        status.revalidate()
        status.repaint()
        val sourceKey = view?.let { "${it.id}|${it.source}" }
        if (sourceKey != sourceKeyShown) { sourceKeyShown = sourceKey; renderSource(view) }
        loadChanges(view)
    }

    private fun heading(title: String, vararg right: javax.swing.JComponent) = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(12), 0)).apply {
        border = JBUI.Borders.emptyTop(6)
        add(JBLabel(title).apply { font = font.deriveFont(java.awt.Font.BOLD) })
        right.forEach(::add)
    }

    /** "Changed in this run": the entries the active script changed, from `network.list` with the script's query. */
    private fun loadChanges(view: ScriptView?) {
        current = view
        val seq = ++changesSeq
        val client = controller.client
        val params = view?.let { v -> target?.let { ScriptView.changesParams(v, it) } }
        if (view == null || client == null || params == null) { showChanges(null, view, null); return }
        scope.launch {
            val page = runCatching { client.call("network.list", params).result.jsonObject }
            withContext(Dispatchers.Main) { if (seq == changesSeq) showChanges(page.getOrNull()?.let { ScriptView.changes(it) }, view, page.exceptionOrNull()?.message) }
        }
    }

    private fun showChanges(result: io.yamsergey.dta.present.script.Changes?, view: ScriptView?, problem: String?) {
        // The same read again leaves the list as it is (no flicker every few seconds).
        val key = Triple(result, problem, view?.changesQuery)
        if (key == changesKey) return
        changesKey = key
        changes.removeAll()
        if (view?.changesQuery == null) { changes.revalidate(); changes.repaint(); return }
        val query = view.changesQuery!!
        val head = heading("Changed in this run", *listOfNotNull(
            result?.countText?.let { JBLabel(it).apply { foreground = JBColor.GRAY } },
            result?.takeIf { it.rows.isNotEmpty() }?.let { ActionLink("Show in Network →") { showInNetwork(query) } },
            result?.emptyText?.let { JBLabel("none").apply { foreground = JBColor.GRAY } },
        ).toTypedArray())
        changes.add(head, BorderLayout.NORTH)
        when {
            problem != null -> changes.add(JBLabel(problem).apply { foreground = DtaColors.of("status-server") }, BorderLayout.CENTER)
            result == null -> Unit
            result.rows.isEmpty() -> Unit
            else -> changes.add(rowsOf(result, query), BorderLayout.CENTER)
        }
        changes.revalidate()
        changes.repaint()
    }

    /** The mock's bordered table: a Time / Request / Change header, plain text, the cut rows counted under it. */
    private fun rowsOf(result: io.yamsergey.dta.present.script.Changes, query: String): JPanel {
        val model = object : javax.swing.table.DefaultTableModel(arrayOf("Time", "Request", "Change"), 0) {
            override fun isCellEditable(row: Int, column: Int) = false
        }
        result.rows.forEach { model.addRow(arrayOf(it.time, it.request, it.change)) }
        val table = com.intellij.ui.table.JBTable(model).apply {
            name = "script-changes"
            setShowGrid(false)
            intercellSpacing = java.awt.Dimension(JBUI.scale(8), 0)
            tableHeader.reorderingAllowed = false
            autoResizeMode = javax.swing.JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS
            columnModel.getColumn(0).apply { preferredWidth = JBUI.scale(110); minWidth = JBUI.scale(96); maxWidth = JBUI.scale(120) }
            columnModel.getColumn(1).preferredWidth = JBUI.scale(300)
            columnModel.getColumn(2).preferredWidth = JBUI.scale(220)
            columnModel.getColumn(0).cellRenderer = object : javax.swing.table.DefaultTableCellRenderer() {
                override fun getTableCellRendererComponent(t: javax.swing.JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int) =
                    super.getTableCellRendererComponent(t, v, sel, foc, r, c).also { if (!sel) foreground = JBColor.GRAY }
            }
            rowSelectionAllowed = false
            setDefaultRenderer(Any::class.java, object : javax.swing.table.DefaultTableCellRenderer() {
                override fun getTableCellRendererComponent(t: javax.swing.JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int) =
                    super.getTableCellRendererComponent(t, v, sel, foc, r, c).also { toolTipText = v?.toString() }
            })
        }
        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.emptyTop(4)
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.customLine(JBColor.border())
                add(table.tableHeader, BorderLayout.NORTH)
                add(table, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
            result.moreText?.let { add(ActionLink(it) { showInNetwork(query) }.apply { border = JBUI.Borders.emptyTop(2) }, BorderLayout.SOUTH) }
        }
    }

    /** "Source": the script read-only, 20 lines, then "Show all N lines"; Open in Editor. */
    private fun renderSource(view: ScriptView?) {
        sourceBox.removeAll()
        val source = view?.source
        if (view == null || source == null) { sourceBox.revalidate(); sourceBox.repaint(); return }
        val id = view.id
        val open = ActionLink("Open in Editor") { openInEditor(id, source) }
        sourceBox.add(heading("Source", JBLabel(view.sourceCaption ?: "").apply { foreground = JBColor.GRAY }, open), BorderLayout.NORTH)
        val editor = io.yamsergey.dta.studio.network.BodyEditor(project)
        val head = ScriptView.sourceHead(source)
        editor.show(head.text, "js")
        sourceShown = head.text
        // The frame holds the editor and, under its lines, the link that shows the rest (as in the mock).
        val frame = JPanel(BorderLayout()).apply { name = "script-source-frame"; border = JBUI.Borders.customLine(JBColor.border()) }
        val body = JPanel(BorderLayout()).apply { add(editor, BorderLayout.CENTER) }
        fun size(text: String) {
            val lines = text.removeSuffix("\n").split('\n').size
            body.preferredSize = java.awt.Dimension(JBUI.scale(200), sourceHeight(lines))
        }
        size(head.text)
        frame.add(body, BorderLayout.CENTER)
        head.showAll?.let { label ->
            var link: ActionLink? = null
            link = ActionLink(label) {
                editor.show(source.removeSuffix("\n"), "js")
                sourceShown = source
                size(source)
                link?.let(frame::remove)
                frame.revalidate(); frame.repaint()
            }.apply { border = JBUI.Borders.empty(2, 6) }
            frame.add(link, BorderLayout.SOUTH)
        }
        sourceBox.add(JPanel(BorderLayout()).apply { border = JBUI.Borders.emptyTop(4); add(frame, BorderLayout.CENTER) }, BorderLayout.CENTER)
        sourceBox.revalidate()
        sourceBox.repaint()
    }

    /** The file the script was installed from here; else a read-only copy named `script <id>.js` (it came from the CLI or an agent). */
    private fun openInEditor(id: String?, source: String) {
        val remembered = ScriptNames.path(id)?.let { com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(it) }
        if (remembered != null) { FileEditorManager.getInstance(project).openFile(remembered, true); return }
        val type = com.intellij.openapi.fileTypes.FileTypeManager.getInstance().getFileTypeByExtension("js")
        val copy = com.intellij.testFramework.LightVirtualFile("script ${id ?: "source"}.js", type, source).apply { isWritable = false }
        FileEditorManager.getInstance(project).openFile(copy, true)
    }

    private fun chooseFile() {
        val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor("js").withTitle("Install Network Script")
        FileChooser.chooseFile(descriptor, project, null)?.let(::install)
    }

    private fun currentEditor() {
        val file = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        if (file == null) return showError("No file is open in the editor.", null, null)
        install(file)
    }

    private fun install(file: VirtualFile) {
        val document = FileDocumentManager.getInstance().getDocument(file)
        val source = document?.text ?: String(file.contentsToByteArray(), file.charset)
        val params = target ?: return showError("Choose an app with DTA inside.", null, null)
        showError(null, null, null)
        run("network.script.set", JsonObject(params + ("source" to JsonPrimitive(source))), onError = { message ->
            val e = ScriptView.installError(message)
            showError("${file.name}: ${e.message}", file, e.line)
        }) { result ->
            // D-024: the Network tab names the script by its file, and Edit opens it.
            ((result as? JsonObject)?.get("id") as? JsonPrimitive)?.content?.let { io.yamsergey.dta.studio.network.ScriptNames.remember(it, file.path) }
            refresh()
        }
    }

    private fun showError(message: String?, file: VirtualFile?, line: Int?) {
        error.removeAll()
        if (message != null) {
            error.add(JBLabel(message).apply { foreground = DtaColors.of("status-server"); setCopyable(true) })
            if (file != null && line != null) {
                error.add(ActionLink("Go to line $line") { OpenFileDescriptor(project, file, line - 1, 0).navigate(true) })
            }
        }
        error.revalidate()
        error.repaint()
    }

    private fun run(operation: String, params: JsonObject? = target, onError: (String) -> Unit = { showError(it, null, null) }, then: (kotlinx.serialization.json.JsonElement?) -> Unit) {
        val client = controller.client ?: return
        val p = params ?: return
        scope.launch {
            val result = runCatching { client.call(operation, p) }
            withContext(Dispatchers.Main) {
                result.onSuccess { then(it.result) }.onFailure { onError(it.message ?: it.javaClass.simpleName) }
            }
        }
    }
}
