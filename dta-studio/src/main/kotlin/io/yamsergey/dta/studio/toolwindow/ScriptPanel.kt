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
import io.yamsergey.dta.studio.ui.StatusLine
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.present.context.ContextState
import io.yamsergey.dta.present.script.ScriptListView
import io.yamsergey.dta.present.script.ScriptView
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.network.ScriptNames
import io.yamsergey.dta.studio.ui.DtaColors
import io.yamsergey.dta.studio.ui.StatementMark
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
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
 * The Script view (FR-013, spec 081): the app's network scripts as a list in the order they run — name,
 * origin, an on/off switch, hits this run, a rule's target and action, what keeps one from applying — and,
 * for the selected one, what it changed in this run and its source; install from a file or the current
 * editor; remove the selected one; turn all rules off; and the log. Refreshed when shown, after every action and when the
 * app pushes a change (`network.script.changed`); read on a clock as well, for what no push tells (log lines, a lost watch).
 */
class ScriptPanel(
    private val project: Project,
    private val controller: ContextController,
    private val scope: CoroutineScope,
    /** Feature 079: sets the Network query to this line and shows the Network tab. */
    private val showInNetwork: (String) -> Unit = {},
    /** How often the tab reads again while it is visible, beside the pushed changes. */
    private val refreshMs: Long = 5_000,
) : JPanel(BorderLayout()) {
    private val status = JPanel(BorderLayout())
    /** Spec 081: what the list showed last (a read that changes nothing leaves the rows as they are). */
    private var listShown: ScriptListView? = null
    private var selectedId: String? = null
    private var listView: ScriptListView? = null
    /** Sources of rule scripts by id and install time: the list leaves sources out, a rule row needs its header. */
    private val ruleSources = HashMap<String, String>()
    private val turnOff = JButton(ScriptListView.TURN_OFF)
    private val error = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0))
    private val log = JBTextArea(8, 40).apply { isEditable = false; font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, font.size) }
    /** Feature 079: what the active script changed in this run, and its source. */
    private val changes = JPanel(BorderLayout())
    private val sourceBox = JPanel(BorderLayout())
    private var current: ScriptView? = null
    private var sourceShown = ""
    private var sourceKeyShown: String? = null
    private var changesKey: Triple<io.yamsergey.dta.present.script.Changes?, String?, Pair<String?, String>>? = null
    private var changesSeq = 0
    private val clear = JButton("Clear")
    private var since = 0L
    private var target: JsonObject? = null

    init {
        val fromFile = JButton("Install from File…").apply { addActionListener { chooseFile() } }
        val fromEditor = JButton("Install Current Editor").apply { addActionListener { currentEditor() } }
        clear.toolTipText = "Remove the selected script"
        clear.addActionListener { selectedId?.let { id -> run("network.script.remove", withParams("id" to JsonPrimitive(id))) { refresh() } } }
        turnOff.toolTipText = "Turn off every rule made by the rule editor; user scripts stay as they are"
        turnOff.addActionListener { turnAllRulesOff() }
        val refresh = JButton("Refresh").apply { addActionListener { refresh() } }
        // The five buttons need about 700 px: the row wraps when the tab is narrower (079).
        val actions = WrappedRow(JBUI.scale(6), JBUI.scale(4)).apply { listOf(fromFile, fromEditor, clear, turnOff, refresh).forEach(::add) }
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
    private var watcher: kotlinx.coroutines.Job? = null
    private var watched: JsonObject? = null
    private var visibleNow = false
    /** The read now running; an older one that answers late is dropped. */
    private var refreshSeq = 0
    /** The last read started; the clock does not start another while it runs, or a read slower than the clock would never be shown. */
    private var reading: kotlinx.coroutines.Job? = null

    /** The tab is shown or hidden: shown, it reads at once, on every push and every [refreshMs]; hidden, it reads and watches nothing. */
    internal fun shownNow(visible: Boolean) {
        ticker?.cancel()
        ticker = null
        visibleNow = visible
        if (!visible) { watcher?.cancel(); watcher = null; return }
        refresh()
        watch()
        ticker = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(refreshMs)
                withContext(Dispatchers.Main) { if (reading?.isActive != true) refresh(); if (watcher?.isActive != true) watch() }
            }
        }
    }

    /** Follows the app's pushed script changes; each is read at once (the pushes that come while it is read, as one). */
    private fun watch() {
        watcher?.cancel()
        watcher = null
        val client = controller.client ?: return
        val params = target ?: return
        watched = params
        watcher = scope.launch {
            // A watch that ends (the daemon was replaced) is started again by the clock; until then the clock reads.
            runCatching { client.scriptChanges(params).conflate().collect { withContext(Dispatchers.Main) { refresh() }?.join() } }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        }
    }

    /**
     * The button row and the section headings. Its height comes from the width the scrolled column gives it now, not from the width it had at the last layout:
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
            selectedId = null
            listKey = null
            ruleSources.clear()
            log.text = ""
        }
        if (visibleNow && (next != watched || watcher?.isActive != true)) watch()
        refresh()
    }

    private fun withParams(vararg extra: Pair<String, kotlinx.serialization.json.JsonElement>): JsonObject? = target?.let { JsonObject(it + extra) }

    fun refresh(): kotlinx.coroutines.Job? {
        val client = controller.client
        val params = target
        val seq = ++refreshSeq
        if (client == null || params == null) { renderList(null, "Choose an app with DTA inside."); renderSelected(null); return null }
        return scope.launch {
            val list = runCatching { client.call("network.script.list", params).result.jsonObject }
            // A rule's row shows its target and action, read from its header: ask for the source once per rule and install.
            val keys = list.getOrNull()?.let(ScriptListView::ruleKeys).orEmpty()
            keys.forEach { (id, key) ->
                if (key !in ruleSources) runCatching { ScriptView.from(client.call("network.script.status", JsonObject(params + ("id" to JsonPrimitive(id)))).result.jsonObject).source }.getOrNull()?.let { ruleSources[key] = it }
            }
            val view = list.getOrNull()?.let { l -> ScriptListView.from(l, keys.mapNotNull { (id, key) -> ruleSources[key]?.let { id to it } }.toMap()) }
            val chosen = view?.rows?.firstOrNull { it.id == selectedId } ?: view?.rows?.firstOrNull()
            val detail = chosen?.let { c -> runCatching { ScriptView.from(client.call("network.script.status", JsonObject(params + ("id" to JsonPrimitive(c.id)))).result.jsonObject) } }
            val page = runCatching { ScriptView.log(client.call("network.script.logs", JsonObject(params + ("since" to JsonPrimitive(since)))).result.jsonObject) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (seq != refreshSeq) return@withContext
                // The first script is the selected one until another is clicked; Clear takes the selected one.
                selectedId = chosen?.id
                renderList(view, list.exceptionOrNull()?.message)
                renderSelected(detail?.getOrNull()?.let { d -> chosen.let { d.copy(rule = chosen.rule ?: d.rule) } })
                page?.let { p ->
                    p.lost?.let { log.append("${it.kind.glyph} ${it.detail}\n") }
                    p.lines.forEach { log.append(it.text + "\n") }
                    since = p.next
                }
            }
        }.also { reading = it }
    }

    /** "Turn all rules off": every rule that is on is turned off; user scripts stay as they are. */
    private fun turnAllRulesOff() {
        val client = controller.client ?: return
        val params = target ?: return
        val ids = listView?.rulesOn.orEmpty()
        scope.launch {
            val failure = runCatching { ids.forEach { id -> client.call("network.script.enable", JsonObject(params + mapOf("id" to JsonPrimitive(id), "off" to JsonPrimitive(true)))) } }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                if (failure != null) showError(failure.message ?: failure.javaClass.simpleName, null, null) else showError(null, null, null)
                refresh()
            }
        }
    }

    /** The list: one row per script, in run order (spec 081). The same read again leaves the rows as they are. */
    private fun renderList(view: ScriptListView?, problem: String?) {
        listView = view
        val shown = view?.copy(rows = view.rows)
        val key = Triple(shown, problem, selectedId)
        if (key == listKey) return
        listKey = key
        status.removeAll()
        val column = JPanel().apply { layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS); isOpaque = false }
        if (view == null) {
            // D-416: wrapped to the tab's width and whole on hover; a stall's reason is longer than a line.
            status.add(StatusLine().also { it.text = problem }.label, BorderLayout.NORTH)
        } else {
            column.add(JBLabel(view.headline).apply { name = "script-headline"; alignmentX = 0f; border = JBUI.Borders.empty(2, 0, 4, 0) })
            val selected = view.rows.firstOrNull { it.id == selectedId } ?: view.rows.firstOrNull()
            view.rows.forEach { row -> column.add(rowOf(row, row.id == selected?.id).apply { alignmentX = 0f }) }
        }
        clear.isEnabled = view?.rows?.isNotEmpty() == true
        turnOff.isEnabled = view?.canTurnRulesOff == true
        status.add(column, BorderLayout.CENTER)
        status.revalidate()
        status.repaint()
    }

    private var listKey: Triple<ScriptListView?, String?, String?>? = null

    /** One script: the switch, its name and origin, hits this run; a rule's target and action; what keeps it from applying. */
    private fun rowOf(row: ScriptView, selected: Boolean): JPanel {
        val first = JPanel(com.intellij.util.ui.WrapLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(com.intellij.ui.components.JBCheckBox("", row.enabled).apply {
                name = "script-switch-${row.id}"
                toolTipText = if (row.enabled) "On: turn this script off" else "Off: turn this script on"
                isOpaque = false
                addActionListener { run("network.script.enable", withParams("id" to JsonPrimitive(row.id), "off" to JsonPrimitive(!isSelected))) { refresh() } }
            })
            // A long name ends in "…" and the tooltip says it whole: its room is the row's less the switch, origin and hits.
            add(FittedLabel(row.name) { label ->
                val column = javax.swing.SwingUtilities.getAncestorOfClass(Column::class.java, label)
                val others = label.parent?.components?.filter { it !== label }.orEmpty()
                if (column == null) 0 else (column.width - JBUI.scale(24 + 8) - others.sumOf { it.preferredSize.width } - JBUI.scale(8) * (others.size + 3)).coerceAtLeast(JBUI.scale(60))
            }.apply { name = "script-name-${row.id}"; font = font.deriveFont(java.awt.Font.BOLD); if (!row.enabled) foreground = JBColor.GRAY })
            add(JBLabel(row.origin).apply { name = "script-origin-${row.id}"; foreground = JBColor.GRAY })
            add(JBLabel(row.hitsText).apply { name = "script-hits-${row.id}"; foreground = JBColor.GRAY; toolTipText = "${row.counters}. ${ScriptView.COUNTERS_TIP}" })
        }
        val lines = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            isOpaque = false
            border = JBUI.Borders.emptyLeft(JBUI.scale(26))
            row.rule?.let { r -> add(io.yamsergey.dta.studio.ui.WrappingText(r.text, JBColor.foreground()).apply { name = "script-rule-${row.id}"; alignmentX = 0f }) }
            row.statements.forEach { s ->
                add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply { isOpaque = false; alignmentX = 0f; add(StatementMark(s)); add(JBLabel(s.detail)) })
            }
        }
        return JPanel(BorderLayout()).apply {
            name = "script-row-${row.id}"
            border = JBUI.Borders.empty(3, 4)
            if (selected) { background = com.intellij.util.ui.UIUtil.getListSelectionBackground(false); isOpaque = true } else isOpaque = false
            add(first, BorderLayout.NORTH)
            if (lines.componentCount > 0) add(lines, BorderLayout.CENTER)
            val select = object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent) { if (selectedId != row.id) { selectedId = row.id; refresh() } }
            }
            addMouseListener(select)
            first.addMouseListener(select)
            lines.addMouseListener(select)
        }
    }

    /** What the selected script changed in this run, and its source. */
    private fun renderSelected(view: ScriptView?) {
        val sourceKey = view?.let { "${it.id}|${it.source}" }
        if (sourceKey != sourceKeyShown) { sourceKeyShown = sourceKey; renderSource(view) }
        loadChanges(view)
    }

    /** A section's name and what goes with it; what does not fit beside the name goes under it (PLUGIN-103). */
    private fun heading(title: String, vararg right: javax.swing.JComponent) = WrappedRow(JBUI.scale(12), 0).apply {
        border = JBUI.Borders.emptyTop(6)
        // A script's long name ends in "…" and is said whole by the tooltip: the column's room, as the row wraps by it.
        add(FittedLabel(title) { label ->
            val column = javax.swing.SwingUtilities.getAncestorOfClass(Column::class.java, label)
            (column?.width ?: 0) - JBUI.scale(24) - 2 * JBUI.scale(12)
        }.apply { font = font.deriveFont(java.awt.Font.BOLD) })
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
            withContext(Dispatchers.Main) { if (seq == changesSeq) showChanges(page.getOrNull()?.let { ScriptView.changes(it, scriptId = view.id) }, view, page.exceptionOrNull()?.message) }
        }
    }

    private fun showChanges(result: io.yamsergey.dta.present.script.Changes?, view: ScriptView?, problem: String?) {
        // The same read again leaves the list as it is (no flicker every few seconds).
        // The heading names the script once there are two, so a second one added is a change too.
        val title = "Changed in this run" + (view?.name?.takeIf { (listView?.rows?.size ?: 0) > 1 }?.let { " · $it" } ?: "")
        val key = Triple(result, problem, view?.changesQuery to title)
        if (key == changesKey) return
        changesKey = key
        changes.removeAll()
        if (view == null) { changes.revalidate(); changes.repaint(); return }
        val query = view.changesQuery
        val head = heading(title, *listOfNotNull(
            result?.countText?.let { JBLabel(it).apply { foreground = JBColor.GRAY } },
            result?.takeIf { it.rows.isNotEmpty() }?.let { ActionLink("Show in Network →") { showInNetwork(query) } },
            result?.emptyText?.let { JBLabel("none").apply { foreground = JBColor.GRAY } },
        ).toTypedArray())
        changes.add(head, BorderLayout.NORTH)
        when {
            problem != null -> changes.add(StatusLine().also { it.text = problem }.label.apply { foreground = DtaColors.of("status-server") }, BorderLayout.CENTER)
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
        // The same file again replaces its script (it keeps its place in the list); another file adds one.
        val same = listView?.rows?.firstOrNull { ScriptNames.path(it.id) == file.path }?.id
        val set = params + mapOf("source" to JsonPrimitive(source), "name" to JsonPrimitive(file.name)) + (same?.let { mapOf("id" to JsonPrimitive(it)) } ?: emptyMap())
        run("network.script.set", JsonObject(set), onError = { message ->
            val e = ScriptView.installError(message)
            showError("${file.name}: ${e.message}", file, e.line)
        }) { result ->
            // D-024: the Network tab names the script by its file, and Edit opens it.
            ((result as? JsonObject)?.get("id") as? JsonPrimitive)?.content?.let { selectedId = it; io.yamsergey.dta.studio.network.ScriptNames.remember(it, file.path) }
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
                // A failed action says so until the next one that works.
                result.onSuccess { showError(null, null, null); then(it.result) }.onFailure { onError(it.message ?: it.javaClass.simpleName) }
            }
        }
    }
}
