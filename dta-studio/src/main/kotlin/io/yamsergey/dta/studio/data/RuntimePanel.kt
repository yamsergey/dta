package io.yamsergey.dta.studio.data

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.present.data.PropertyRows
import io.yamsergey.dta.present.data.ReadReasons
import io.yamsergey.dta.present.data.RuntimeText
import io.yamsergey.dta.protocol.data.FunctionList
import io.yamsergey.dta.present.Units
import io.yamsergey.dta.protocol.data.DiReport
import io.yamsergey.dta.protocol.data.InvokeResult
import io.yamsergey.dta.protocol.data.NavHostInfo
import io.yamsergey.dta.protocol.data.NavigationState
import io.yamsergey.dta.protocol.data.RuntimeActivities
import io.yamsergey.dta.protocol.data.ThreadList
import io.yamsergey.dta.protocol.data.ViewModelInfo
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.data.ViewModelPart
import io.yamsergey.dta.protocol.rpc.DtaJson
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.studio.ui.CountedTreeRenderer
import io.yamsergey.dta.studio.ui.EmptyState
import io.yamsergey.dta.studio.ui.JsonValueView
import io.yamsergey.dta.studio.ui.NavSplit
import io.yamsergey.dta.studio.ui.StatusLine
import io.yamsergey.dta.studio.ui.StripAction
import io.yamsergey.dta.studio.ui.TabIcons
import io.yamsergey.dta.studio.ui.TreeRowFit
import io.yamsergey.dta.studio.ui.actionStrip
import io.yamsergey.dta.studio.ui.MonoTable
import io.yamsergey.dta.studio.ui.monoFont
import io.yamsergey.dta.studio.ui.adaptiveSplitter
import io.yamsergey.dta.present.data.ThreadRows
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.table.AbstractTableModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

private typealias Section = RuntimeSection

/**
 * The Runtime tab (feature 028 US5, redesigned in 075): activities, navigation hosts, ViewModels, functions, memory,
 * threads and DI graphs (035) in a tree; the selected part on the right — a ViewModel's properties edited in
 * place as JSON (feature 031: a preview in the table, the selected value formatted below), a back stack with Navigate… and Back, functions with Invoke…, memory snapshots (074).
 */
class RuntimePanel(
    private val project: Project,
    private val scope: CoroutineScope,
    private val ui: (Runnable) -> Unit = { SwingUtilities.invokeLater(it) },
    private val now: () -> String = { java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")) },
    private val call: suspend (String, JsonObject) -> JsonObject,
) : JPanel(BorderLayout()) {
    private data class Item(val section: Section, val label: String, val detail: String = "", val host: NavHostInfo? = null, val vm: ViewModelInfo? = null) {
        /** A row reads as its label (a data class would print the whole ViewModel with the agents' how text, D-300). */
        override fun toString() = if (detail.isEmpty()) label else "$label  $detail"
    }

    /** The one statement line above the content: about the section shown, reset whenever another is chosen (075). */
    internal val statusLine: String get() = status.value
    internal val statusTooltip: String? get() = status.label.toolTipText
    private val status = StatusLine()
    private var counts = RuntimeCounts()
    private var section: Section? = null
    private var item: String? = null
    private val root = DefaultMutableTreeNode()
    private var viewModelsWanted = false
    private val treeModel = DefaultTreeModel(root)
    val tree = object : Tree(treeModel) {
        /** Truncation rules, rule 4: class, id and owner of a ViewModel, whatever the row shows of them. */
        override fun getToolTipText(e: java.awt.event.MouseEvent): String? {
            val node = (getPathForLocation(e.x, e.y)?.lastPathComponent as? DefaultMutableTreeNode)?.userObject
            // D-192: a section name or an item that the pane cuts has its whole text in the tooltip.
            if (node is Section) return node.label
            val item = node as? Item ?: return null
            val vm = item.vm ?: return (item.label + item.detail.takeIf { it.isNotEmpty() }?.let { "  $it" }.orEmpty())
            return listOfNotNull(vm.className, vm.id, vm.owner).joinToString(" · ")
        }
    }.also { javax.swing.ToolTipManager.sharedInstance().registerComponent(it) }
    private val cards = CardLayout()
    private val right = JPanel(cards)
    /** The text view's text (what tests read). */
    internal fun textShown(): String = text.text
    private val text = JBTextArea().apply { isEditable = false; font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(12f)) }
    private val textActions = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0))

    private var rows: PropertyRows? = null
    private val propsModel = object : AbstractTableModel() {
        override fun getRowCount() = rows?.rows?.size ?: 0
        override fun getColumnCount() = 3
        override fun getColumnName(column: Int) = listOf("Property", "Kind", "Value")[column]
        override fun getValueAt(row: Int, column: Int): Any = rows!!.rows[row].let { listOf((if (it.editable) "✎ " else "") + it.label, it.kind, rows!!.preview(row))[column] }
        // In the cell only a short scalar (its preview is the whole value); the rest in the viewer below (031).
        override fun isCellEditable(row: Int, column: Int) = column == 2 && rows!!.inlineEditable(row)
        override fun setValueAt(value: Any?, row: Int, column: Int) {
            val (op, params) = runCatching { rows!!.edit(row, value?.toString() ?: "") }.getOrElse { status.text = it.message; return }
            val keep = rows!!.rows[row].label
            write(op, JsonObject(params.mapValues { JsonPrimitive(it.value) })) { reloadViewModels(currentVm?.id, keep) }
        }
    }
    val propsTable = MonoTable(propsModel).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        font = monoFont()
        rowHeight = JBUI.scale(25)
        // The value preview gets the room; name and kind stay narrow.
        listOf(30, 12, 58).forEachIndexed { i, w -> columnModel.getColumn(i).preferredWidth = w * 10 }
        // Feature 079 (D2): the value cell is a summary of the value as wide as its column; the tooltip is the pretty value.
        columnModel.getColumn(2).cellRenderer = ValueCell()
        // D-405: a name cut to its column is read whole on hover, not the table's hint.
        columnModel.getColumn(0).cellRenderer = object : javax.swing.table.DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(table: javax.swing.JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): java.awt.Component =
                super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column).also { toolTipText = value?.toString() }
        }
    }
    /** Feature 079 (D2): the Value column's cell: the row's summary cut to the column, the pretty value (40 lines) on hover. */
    private inner class ValueCell : javax.swing.table.DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(table: javax.swing.JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): java.awt.Component {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            val r = rows ?: return this
            if (row >= r.rows.size) return this
            val fm = getFontMetrics(monoFont())
            val room = table.columnModel.getColumn(column).width - insets.left - insets.right - JBUI.scale(2)
            text = r.summary(row, room) { fm.stringWidth(it) }
            toolTipText = r.tooltip(row).let { "<html><pre>" + it.replace("&", "&amp;").replace("<", "&lt;") + "</pre></html>" }
            return this
        }
    }

    /** Feature 079: Property and Kind fit their words, the value column takes the rest of the window (the mockup's widths); narrow, Property gives way. */
    private val propsWidths = io.yamsergey.dta.studio.ui.TableWidths(propsTable, rest = 2, yields = 0) {
        (0 until minOf(propsTable.rowCount, io.yamsergey.dta.present.data.ColumnWidths.MAX_ROWS)).map { r -> (0 until propsTable.columnCount).map { c -> propsTable.getValueAt(r, c).toString().replace('\n', ' ') } }
    }

    /** The selected property's value, readable and editable (feature 031); the whole ViewModel when none is chosen. */
    val valueView = JsonValueView(project)
    /** Threads grouped, in words, with the chosen one's stack (feature 032). */
    val threadsView = ThreadsView()
    /** DI graphs as a tree, the chosen binding's links, its neighbourhood or the whole graph drawn (feature 037). */
    val diView = DiView()
    /** Heap snapshots by class, their comparison, instances and fields (feature 074); opening it takes no snapshot. */
    val memoryPanel = MemoryPanel(project, scope, ui, openView = { target, ref -> openLinked(target, ref) }, call = call)
    private var activityRows: List<ActivityRows.Row> = emptyList()
    private val activitiesModel = object : AbstractTableModel() {
        override fun getRowCount() = activityRows.size
        override fun getColumnCount() = ActivityRows.columns.size
        override fun getColumnName(column: Int) = ActivityRows.columns[column]
        override fun getValueAt(row: Int, column: Int): Any = activityRows[row].let { r ->
            when (column) { 0 -> "    ".repeat(r.depth) + r.name; 1 -> r.state; 2 -> r.task; else -> r.details }
        }
    }
    /** The activities and their fragments as rows (075, R4). */
    val activitiesTable = MonoTable(activitiesModel).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        font = monoFont()
        rowHeight = JBUI.scale(25)
        emptyText.text = "No activity"
    }
    private var currentVm: ViewModelInfo? = null
    private var currentHost: NavHostInfo? = null
    private var functions: FunctionList? = null

    /** One empty state for every section with nothing to show, and for no section chosen yet (075 rule 4). */
    val sectionState = EmptyState(RuntimeCaptions.choose)
    val unavailableState = EmptyState()
    private val outer = CardLayout()
    private val shell = JPanel(outer)
    private var unavailable = false
    /** False while the tab says the app has no DTA (one empty state in place of everything). */
    val bodyShown: Boolean get() = !unavailable
    /** The card the content shows now (what the tests read). */
    internal var cardShown: String = NONE
        private set
    private var navSplit: NavSplit? = null
    /** True while the list is the combo above the content (the window is under 700 px). */
    val narrow: Boolean get() = navSplit?.narrow == true
    val navComboText: String get() = navSplit?.comboText.orEmpty()
    /** The combo above the content, also while the wide layout keeps it out of the hierarchy (what the tests read). */
    internal val navCombo: javax.swing.JComponent get() = navSplit!!.comboLine

    private val strip = actionStrip(
        "DtaRuntime", this,
        stripAction(RuntimeAction.READ, TabIcons.refresh) { reread() },
        stripAction(RuntimeAction.NAVIGATE, AllIcons.Actions.Forward) { navigate() },
        stripAction(RuntimeAction.BACK, AllIcons.Actions.Back) { back() },
        stripAction(RuntimeAction.INVOKE, TabIcons.run) { invoke() },
        stripAction(RuntimeAction.COPY_ALL, TabIcons.copy) { threadsView.copyAll() },
        stripAction(RuntimeAction.COPY_STACK, TabIcons.copy, enabled = { threadsView.hasSelection }) { threadsView.copyStack() },
    )

    private fun stripAction(a: RuntimeAction, icon: javax.swing.Icon, enabled: () -> Boolean = { true }, run: () -> Unit) =
        StripAction(icon, { RuntimeCaptions.label(section, a) }, enabled, run)

    /** The split gives the table less height (the viewer's Graph asks for more): the chosen row is scrolled back into view. */
    private fun keepSelectionShown(scroll: JBScrollPane) {
        var height = 0
        scroll.viewport.addChangeListener {
            val now = scroll.viewport.height
            if (now == height) return@addChangeListener
            height = now
            val row = propsTable.selectedRow
            if (row >= 0 && now > 0) propsTable.scrollRectToVisible(java.awt.Rectangle(propsTable.visibleRect.x, row * propsTable.rowHeight, 1, propsTable.rowHeight))
        }
    }

    /** The strip's tooltips now, in order (what the tests and the screen reader see). */
    val stripTexts: List<String> get() = RuntimeCaptions.strip(section).map { it.second }

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.rowHeight = JBUI.scale(25)
        tree.cellRenderer = object : CountedTreeRenderer() {
            override fun customize(c: ColoredTreeCellRenderer, value: Any?): String = when (val o = (value as? DefaultMutableTreeNode)?.userObject) {
                is Section -> {
                    c.icon = iconOf(o)
                    c.font = UIUtil.getTreeFont()
                    val count = RuntimeCaptions.count(o, counts)
                    // D-192: a section name wider than the pane ends in "…" (the tooltip has it whole), never a hard cut.
                    c.append(TreeRowFit.fit(tree, o.label, c.font, TreeRowFit.room(tree, value, c.font, count)), SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    count
                }
                // What the app holds (a ViewModel, a navigation host) is data: mono.
                is Item -> {
                    c.font = monoFont(UIUtil.getTreeFont().size)
                    val metrics = tree.getFontMetrics(c.font)
                    val room = TreeRowFit.room(tree, value, c.font, "")
                    // D-139: the name itself wider than the pane: an ellipsis inside it (the tooltip has the whole), no detail; never a clip.
                    val label = TreeRowFit.fit(tree, o.label, c.font, room)
                    c.append(label)
                    // Truncation rules, rule 4: the name stays whole, the secondary text ends in … at the room that is left.
                    if (label == o.label && o.detail.isNotEmpty()) {
                        val left = if (room <= 0) Int.MAX_VALUE else (room - metrics.stringWidth(o.label)).coerceAtLeast(metrics.stringWidth("  …"))
                        c.append(io.yamsergey.dta.studio.ui.ClassNameFit.end("  " + o.detail, { metrics.stringWidth(it) }, left), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                    ""
                }
                else -> ""
            }
        }
        tree.addTreeSelectionListener { if (!restoring) (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject?.let { open(it) } }
        right.add(sectionState, NONE)
        right.add(JPanel(BorderLayout()).apply {
            add(textActions.apply { border = JBUI.Borders.empty(4, 8) }, BorderLayout.NORTH)
            add(JBScrollPane(text), BorderLayout.CENTER)
        }, TEXT)
        propsTable.toolTipText = "Select a property to see its value. ✎ values: double-click or Edit (JSON: \"text\", 3, true, null, {…})."
        right.add(adaptiveSplitter("dta.runtime.vm.split", 0.4f, JBScrollPane(propsTable).also(::keepSelectionShown), valueView), PROPS)
        right.add(JBScrollPane(activitiesTable), ACTIVITIES_CARD)
        right.add(threadsView, THREADS)
        right.add(diView, DI)
        right.add(memoryPanel, MEMORY)
        propsTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showValue() }
        propsTable.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                val row = propsTable.rowAtPoint(e.point)
                if (e.clickCount == 2 && row >= 0 && !propsModel.isCellEditable(row, propsTable.columnAtPoint(e.point).coerceAtLeast(0))) valueView.beginEdit()
            }
        })
        val content = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(6, 10, 2, 10)
                add(status.label, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(right, BorderLayout.CENTER)
        }
        navSplit = NavSplit(tree, content, { RuntimeCaptions.combo(section, counts, item) }, "dta.runtime.split", 0.28f, mono = false)
        val body = JPanel(BorderLayout())
        body.add(strip.component, BorderLayout.WEST)
        body.add(navSplit, BorderLayout.CENTER)
        shell.add(body, "body")
        shell.add(unavailableState, "unavailable")
        add(shell, BorderLayout.CENTER)
    }

    /** Rule 4 and 5: the tab has nothing to read (no DTA in the app): one phrase in place of everything; null brings the tab back, and whoever shows the tab loads it (D-122). */
    fun showUnavailable(reason: String?, hint: String? = null) {
        val bodyShownBefore = !unavailable
        unavailable = reason != null
        // 079: an app Android paused is the mascot with a second line (network history stays readable); no DTA is the one phrase.
        unavailableState.mascot = reason != null && hint != null
        unavailableState.hint = if (reason != null) hint.orEmpty() else ""
        unavailableState.text = reason.orEmpty()
        outer.show(shell, if (reason != null) "unavailable" else "body")
        // The strip was not updated while hidden: it would come back with the last card's actions.
        if (reason == null && !bodyShownBefore) strip.updateActionsAsync()
        if (reason != null) {
            root.removeAllChildren()
            treeModel.reload()
            counts = RuntimeCounts()
            reading?.cancel()
            choose()
        }
    }

    private fun iconOf(s: Section): javax.swing.Icon = when (s) {
        Section.ACTIVITIES -> TabIcons.activities
        Section.NAVIGATION -> TabIcons.navigation
        Section.VIEWMODELS -> TabIcons.viewmodels
        Section.FUNCTIONS -> TabIcons.functions
        Section.MEMORY -> TabIcons.memory
        Section.THREADS -> TabIcons.threads
        Section.DI -> TabIcons.graph
    }

    /** Nothing chosen: the one empty state says so, and the line above says nothing. */
    private fun choose() = nothing(RuntimeCaptions.choose, null)

    /** A section with nothing to show: the one empty state, in DTA's words; the line above stays empty. */
    private fun nothing(phrase: String, section: Section?) {
        sectionState.text = phrase
        show(NONE, section)
        status.text = ""
    }

    /** Shows [card] for [s] and its item; the strip and the combo follow. */
    private fun show(card: String, s: Section?, item: String? = null) {
        this.section = s
        this.item = item
        cardShown = card
        cards.show(right, card)
        navSplit?.refreshCaption()
        navSplit?.close()
        strip.updateActionsAsync()
        tree.repaint()
    }

    private fun updateCounts(c: RuntimeCounts) {
        counts = c
        tree.repaint()
        navSplit?.refreshCaption()
    }

    /** A link from a heap instance: the Runtime view of that kind. */
    internal fun openLinked(target: io.yamsergey.dta.present.data.MemoryRows.Target, ref: String?) {
        // Where the view can select by id (a ViewModel, a navigation host) the exact one is selected; otherwise the section.
        val exact = ref?.let { id ->
            root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.firstOrNull { n ->
                (n.userObject as? Item)?.let { (target == io.yamsergey.dta.present.data.MemoryRows.Target.VIEWMODELS && it.vm?.id == id) || (target == io.yamsergey.dta.present.data.MemoryRows.Target.NAVIGATION && it.host?.id == id) } == true
            }
        }
        if (exact != null) tree.selectionPath = javax.swing.tree.TreePath(exact.path)
        else selectSection(Section.entries.first { it.label == target.section })
    }

    /** The class of the ViewModel shown (what tests read). */
    internal val currentViewModelClass: String? get() = currentVm?.className

    /** Feature 048: the ViewModels alive now, asked for from the Timeline; read only for this. */
    fun openViewModels(reload: Boolean = false) {
        // D-122: a list read for an earlier run of the app is read again first.
        if (reload || root.childCount == 0) {
            viewModelsWanted = true
            loadSettled()
        } else {
            selectViewModels()
        }
    }

    private fun selectViewModels() {
        val node = root.children().asSequence().map { it as DefaultMutableTreeNode }.firstOrNull { it.userObject == Section.VIEWMODELS } ?: return
        tree.clearSelection()
        tree.selectionPath = javax.swing.tree.TreePath(arrayOf<Any>(root, node))
    }

    /** The strip's Read again: the section shown is read again; nothing shown reads the whole tab. */
    private fun reread() {
        val s = section
        when {
            s == null -> load()
            s == Section.NAVIGATION || s == Section.VIEWMODELS || s == Section.FUNCTIONS || item != null -> load(keep = s)
            else -> (root.children().asSequence().map { it as DefaultMutableTreeNode }.firstOrNull { it.userObject == s }?.userObject)?.let { open(it) }
        }
    }

    /** What one read of the app found; equal answers are equal reads (the settle rule compares them). */
    private data class Snapshot(val acts: Result<RuntimeActivities>, val nav: Result<NavigationState>, val vms: Result<ViewModelList>, val fns: Result<FunctionList>)

    private suspend fun read() = Snapshot(
        attempt { decode(RuntimeActivities.serializer(), call("runtime.activities", EMPTY_PARAMS)) },
        attempt { decode(NavigationState.serializer(), call("runtime.navigation", EMPTY_PARAMS)) },
        attempt { decode(ViewModelList.serializer(), call("runtime.viewmodels", EMPTY_PARAMS)) },
        attempt { decode(FunctionList.serializer(), call("runtime.functions", EMPTY_PARAMS)) },
    )

    private var reading: kotlinx.coroutines.Job? = null

    /** Reads activities, navigation hosts, ViewModels and functions again and rebuilds the list; [keep] is the section chosen again afterwards. */
    fun load(keep: Section? = null) = start(settle = false, keep = keep)

    /**
     * D-122: for an app that has just connected or been chosen: its first answers are partial (the screen is not up), so it reads
     * again until two answers in a row agree. A later load supersedes this one.
     */
    fun loadSettled() = start(settle = true)

    private fun start(settle: Boolean, keep: Section? = null) {
        // D-103: nothing of the previous app stays; DI, when it was open, is read again for this one.
        val reopenDi = diOpen
        diOpen = false
        diView.clear()
        choose()
        reading?.cancel()
        reading = scope.launch {
            if (settle) settle(::read, { show(it, reopenDi, keep) }, everyMs = SETTLE_EVERY_MS, maxReads = SETTLE_MAX_READS, same = { a, b -> a.toComparable() == b.toComparable() })
            else show(read().also { kotlinx.coroutines.currentCoroutineContext().ensureActive() }, reopenDi, keep)
        }
    }

    /** Failures compare by their message, not by identity. */
    private fun Snapshot.toComparable() = listOf(acts, nav, vms, fns).map { it.getOrNull() ?: it.exceptionOrNull()?.message }

    /** True while a read puts the selection back on what is shown already: choosing it is not a new opening. */
    private var restoring = false

    private fun show(s: Snapshot, reopenDi: Boolean, keep: Section?) {
        val acts = s.acts; val nav = s.nav; val vms = s.vms; val fns = s.fns
        ui.invoke(Runnable {
            // D-296: the ViewModel and property chosen stay chosen when the ViewModel is still there. Taken from what is chosen now, at every
            // read (a settling reload shows several times: each keeps what the one before selected again).
            val chosen = ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Item)?.vm
            val kept = chosen?.takeIf { currentVm != null && rows != null }?.let { Kept(it, propsTable.selectedRow.takeIf { r -> r >= 0 }?.let { r -> rows?.rows?.getOrNull(r)?.label }) }
            // The app's current values win: nothing read on before this read is shown over it.
            if (vms.isSuccess) pagedByVm.clear()
            // A section opened between two reads of a settling app stays chosen, with what it shows.
            val opened = section.takeIf { item == null }
            root.removeAllChildren()
            for (section in Section.entries) {
                val node = DefaultMutableTreeNode(section)
                when (section) {
                    Section.NAVIGATION -> nav.getOrNull()?.hosts?.forEach { h ->
                        node.add(DefaultMutableTreeNode(Item(section, h.backStack.lastOrNull()?.let { it.route ?: it.label } ?: h.id, "${h.kind} · ${Units.count(h.backStack.size, "entry", "entries")}", host = h)))
                    }
                    Section.VIEWMODELS -> vms.getOrNull()?.viewModels?.forEach { v ->
                        node.add(DefaultMutableTreeNode(Item(section, v.className.substringAfterLast('.'), v.owner ?: "", vm = v)))
                    }
                    else -> Unit
                }
                root.add(node)
            }
            functions = fns.getOrNull()
            counts = RuntimeCounts(
                activities = acts.getOrNull()?.activities?.size, hosts = nav.getOrNull()?.hosts?.size,
                viewModels = vms.getOrNull()?.viewModels?.size, functions = fns.getOrNull()?.functions?.size,
                // Threads and the dependency graph are read when opened: no count before.
                threads = counts.threads, bindings = counts.bindings,
            )
            treeModel.reload()
            for (i in 0 until tree.rowCount) tree.expandRow(i)
            navSplit?.refreshCaption()
            val again = kept?.let { k -> vms.getOrNull()?.viewModels?.firstOrNull { it.id == k.vm.id } }
            // A read that failed or was cut is said once, above the content, in its own words; the counts are in the list.
            (listOfNotNull(nav.exceptionOrNull(), vms.exceptionOrNull()).firstOrNull()?.message
                ?: (nav.getOrNull()?.completeness.orEmpty() + vms.getOrNull()?.completeness.orEmpty()).firstOrNull()?.reason)
                ?.let { status.text = it }
            if (kept != null && again == null && vms.isSuccess) {
                choose()
                status.text = "The ViewModel ${kept.vm.className.substringAfterLast('.')} (${kept.vm.id}) is no longer there."
            }
            if (viewModelsWanted) {
                viewModelsWanted = false
                selectViewModels()
            } else if (kept != null && again != null) {
                val node = root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.first { (it.userObject as? Item)?.vm?.id == again.id }
                tree.selectionPath = javax.swing.tree.TreePath(node.path)
                showViewModel(again, kept.row)
            } else if (reopenDi) {
                selectSection(Section.DI)
            } else if (keep != null) {
                selectSection(keep)
            } else if (opened != null) {
                restoring = true
                try { selectSection(opened) } finally { restoring = false }
            }
        })
    }

    private fun selectSection(s: Section) {
        root.children().asSequence().map { it as DefaultMutableTreeNode }.firstOrNull { it.userObject == s }?.let { tree.selectionPath = javax.swing.tree.TreePath(arrayOf<Any>(root, it)) }
    }

    /** Whether the DI section is the one open (so a new app's DI is read again). */
    private var diOpen = false

    private fun open(o: Any) {
        currentHost = null
        diOpen = o == Section.DI
        // The line above the content is about what is shown: nothing of the section before stays (R2).
        status.text = ""
        section = (o as? Section) ?: (o as? Item)?.section
        item = (o as? Item)?.label
        navSplit?.refreshCaption()
        strip.updateActionsAsync()
        when (o) {
            Section.ACTIVITIES -> showActivities()
            Section.MEMORY -> { show(MEMORY, Section.MEMORY); memoryPanel.load() }
            Section.THREADS -> showThreads()
            Section.DI -> showDi()
            Section.FUNCTIONS -> showFunctions()
            Section.NAVIGATION -> showNavigation()
            Section.VIEWMODELS -> showViewModels()
            is Item -> when {
                o.vm != null -> showViewModel(o.vm)
                o.host != null -> {
                    currentHost = o.host
                    text(RuntimeText.navigation(NavigationState(listOf(o.host))), emptyList())
                    show(TEXT, Section.NAVIGATION, o.label)
                    status.text = "${o.host.kind} host · back stack of ${Units.count(o.host.backStack.size, "entry", "entries")} · read ${now()}"
                }
            }
        }
    }

    private fun showActivities() {
        scope.launch {
            val result = attempt { decode(RuntimeActivities.serializer(), call("runtime.activities", EMPTY_PARAMS)) }
            ui.invoke(Runnable {
                result.fold({ a ->
                    updateCounts(counts.copy(activities = a.activities.size))
                    if (a.activities.isEmpty()) nothing("No activity alive in the app.", Section.ACTIVITIES) else {
                        activityRows = ActivityRows.of(a)
                        activitiesModel.fireTableDataChanged()
                        show(ACTIVITIES_CARD, Section.ACTIVITIES)
                        status.text = "${Units.count(a.activities.size, "activity", "activities")} in process ${a.process} (pid ${a.pid}) · read ${now()}"
                    }
                }, { nothing(it.message ?: it.javaClass.simpleName, Section.ACTIVITIES) })
            })
        }
    }

    private fun showNavigation() {
        show(TEXT, Section.NAVIGATION)
        scope.launch {
            val result = attempt { decode(NavigationState.serializer(), call("runtime.navigation", EMPTY_PARAMS)) }
            ui.invoke(Runnable {
                result.fold({ n ->
                    updateCounts(counts.copy(hosts = n.hosts.size))
                    if (n.hosts.isEmpty()) nothing(n.note?.let { RuntimeCaptions.noFunctions(it) } ?: RuntimeCaptions.noHosts, Section.NAVIGATION)
                    else { text(RuntimeText.navigation(n), emptyList()); status.text = RuntimeCaptions.hosts(n.hosts.size, now()) }
                }, { nothing(it.message ?: it.javaClass.simpleName, Section.NAVIGATION) })
            })
        }
    }

    private fun showViewModels() {
        show(TEXT, Section.VIEWMODELS)
        scope.launch {
            val result = attempt { decode(ViewModelList.serializer(), call("runtime.viewmodels", EMPTY_PARAMS)) }
            ui.invoke(Runnable {
                result.fold({ l ->
                    newer(l)
                    updateCounts(counts.copy(viewModels = l.viewModels.size))
                    if (l.viewModels.isEmpty()) nothing(RuntimeCaptions.noViewModels, Section.VIEWMODELS)
                    else { text(RuntimeText.viewModels(l, forPlugin = true) { vmId, i -> pagedByVm[vmId]?.paged(i) }, emptyList()); status.text = RuntimeCaptions.viewModels(l.viewModels.size, l.viewModels.mapNotNull { it.owner }.distinct().size, now()) }
                }, { nothing(it.message ?: it.javaClass.simpleName, Section.VIEWMODELS) })
            })
        }
    }

    /**
     * [l] is newer than the list's rows: each ViewModel chosen from the list from now on shows what [l] holds. Pages stay
     * while a ViewModel's values are the ones they were read on; once the app's differ, they go.
     */
    private fun newer(l: ViewModelList) {
        val now = l.viewModels.associateBy { it.id }
        pagedByVm.entries.removeAll { (id, read) -> now[id]?.let { it != read.vm } == true }
        root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.forEach { node ->
            val item = node.userObject as? Item ?: return@forEach
            val fresh = item.vm?.let { now[it.id] } ?: return@forEach
            node.userObject = item.copy(vm = fresh)
        }
    }

    private fun navigate() {
        val target = Messages.showInputDialog(project, "A route (product/42) or a deep link (scheme://…):", "Navigate", null)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val params = mutableMapOf<String, JsonElement>(if ("://" in target) "uri" to JsonPrimitive(target) else "route" to JsonPrimitive(target))
        currentHost?.let { params["host"] = JsonPrimitive(it.id) }
        write("runtime.navigate", JsonObject(params)) { load(keep = Section.NAVIGATION) }
    }

    private fun back() = write("runtime.back", JsonObject(currentHost?.let { mapOf("host" to JsonPrimitive(it.id)) } ?: emptyMap())) { load(keep = Section.NAVIGATION) }

    /** The ViewModel (and its rows, with the pages read) chosen when a read of the app began. */
    private class Kept(val vm: ViewModelInfo, val row: String?)

    /** What was read of each ViewModel's cut lists, for the section's summary (D-303). */
    private val pagedByVm = HashMap<String, PropertyRows>()

    private fun showViewModel(vm: ViewModelInfo, select: String? = null) {
        currentVm = vm
        // Pages read of this ViewModel stay, also when the person looked at something else and chose it again.
        rows = PropertyRows(vm).also { fresh -> pagedByVm[vm.id]?.let(fresh::adopt); pagedByVm[vm.id] = fresh }
        propsModel.fireTableDataChanged()
        propsWidths.apply("vm|${vm.id}")
        val row = rows!!.rows.indexOfFirst { it.label == select }
        if (row >= 0) propsTable.setRowSelectionInterval(row, row) else showValue()
        show(PROPS, Section.VIEWMODELS, vm.className.substringAfterLast('.'))
        status.text = "${vm.className} · ${vm.id}" + (vm.owner?.let { " · $it" } ?: "")
    }

    /** The viewer follows the table: the selected property, or the whole ViewModel. */
    private fun showValue() {
        val r = rows ?: return
        val vm = currentVm ?: return
        val i = propsTable.selectedRow
        if (i < 0 || i >= r.rows.size) return valueView.show(
            "All properties of ${vm.className.substringAfterLast('.')}", r.whole(), structured = true, totals = r.wholeTotals(), functions = r.wholeFunctions(),
            paged = r.wholePaged(), onRead = { cut -> r.wholeCut(cut)?.let { (row, own) -> readMore(r, row, own) } }, key = "${vm.id}|",
        )
        val label = r.rows[i].label
        valueView.show(r.header(i), r.pretty(i), r.structured(i), functions = r.functions(i), paged = r.paged(i), onRead = { cut -> readMore(r, i, cut) }, key = "${vm.id}|$label", onApply = if (!r.rows[i].editable) null else { text ->
            runCatching { r.edit(i, text) }.fold(
                { (op, params) -> write(op, JsonObject(params.mapValues { JsonPrimitive(it.value) })) { reloadViewModels(vm.id, label) } },
                { valueView.refuse(it.message ?: "not JSON") },
            )
        })
    }

    /** D-270: reads the next page of a cut list of row [i] (the [cutIndex]th of its cuts); the viewer keeps the items it has. */
    private fun readMore(r: PropertyRows, i: Int, cutIndex: Int) {
        val paged = r.paged(i) ?: return
        val segments = paged.cuts.getOrNull(cutIndex)?.segments ?: return
        val request = paged.begin(cutIndex)
        refreshRead(paged)
        scope.launch {
            val params = JsonObject(mapOf(
                "part" to JsonPrimitive(request.part), "offset" to JsonPrimitive(request.offset), "limit" to JsonPrimitive(request.limit), "depth" to JsonPrimitive(PAGE_DEPTH),
                // As the listing's first page: whole inside its items, a long list there named to be read on.
                "form" to JsonPrimitive("detailed"),
            ))
            val result = attempt { kotlinx.coroutines.withTimeout(READ_TIMEOUT_MS) { decode(ViewModelPart.serializer(), call("runtime.viewmodel", params)) } }
            ui.invoke(Runnable {
                val at = paged.cuts.indexOfFirst { it.segments == segments }
                if (at >= 0) result.fold(
                    { answer -> paged.applied(at, answer) },
                    { e ->
                        // The row says the read's bound (10 s, the mockup's wording), whichever side gave up first.
                        paged.failed(at, if (e is kotlinx.coroutines.TimeoutCancellationException) ReadReasons.timeout(READ_TIMEOUT_MS / 1000) else ReadReasons.of(e.message ?: e.javaClass.simpleName, READ_TIMEOUT_MS / 1000))
                    },
                )
                // The panel may have read its ViewModels again meanwhile: the view follows the rows it shows now.
                refreshRead(paged)
            })
        }
    }

    /**
     * Shows where a read of [paged] stands, when the viewer shows it now: the chosen property's, or all properties (the
     * person may have chosen another meanwhile, or the panel read again).
     */
    private fun refreshRead(paged: io.yamsergey.dta.present.data.PagedValue) {
        val r = rows ?: return
        val vm = currentVm ?: return
        val row = propsTable.selectedRow
        if (row >= 0) { if (r.paged(row) === paged) valueView.refresh(r.header(row), r.pretty(row), functions = r.functions(row)) }
        else if (r.rows.indices.any { r.paged(it) === paged }) {
            valueView.refresh("All properties of ${vm.className.substringAfterLast('.')}", r.whole(), r.wholePaged(), r.wholeTotals(), r.wholeFunctions())
        }
    }

    private fun reloadViewModels(selectId: String?, selectRow: String? = null) {
        scope.launch {
            val list = attempt { decode(ViewModelList.serializer(), call("runtime.viewmodels", EMPTY_PARAMS)) }.getOrNull()
            // After a write: the app's values, not the pages read before it (a write may change more than the ViewModel written).
            ui.invoke(Runnable {
                if (list == null) return@Runnable
                pagedByVm.clear()
                newer(list)
                list.viewModels.firstOrNull { it.id == selectId }?.let { v -> val s = status.text; showViewModel(v, selectRow); status.text = s }
            })
        }
    }

    private fun showDi() {
        show(DI, Section.DI)
        scope.launch {
            val result = attempt { decode(DiReport.serializer(), call("runtime.di", EMPTY_PARAMS)) }
            ui.invoke(Runnable {
                result.fold({ r ->
                    diView.show(r)
                    updateCounts(counts.copy(bindings = r.graphs.sumOf { it.bindings.size }))
                    // No graph: one empty state in place of a page of empty boxes (R5), the reason said once.
                    if (r.graphs.isEmpty()) nothing(RuntimeCaptions.noGraph, Section.DI) else status.text = "${diView.summary} · read ${now()}"
                }, { nothing(it.message ?: it.javaClass.simpleName, Section.DI) })
            })
        }
    }

    private fun showThreads() {
        show(THREADS, Section.THREADS)
        scope.launch {
            val result = attempt { decode(ThreadList.serializer(), call("runtime.threads", EMPTY_PARAMS)) }
            ui.invoke(Runnable {
                result.fold({ list ->
                    threadsView.show(ThreadRows(list), RuntimeText.threads(list))
                    updateCounts(counts.copy(threads = list.threads.size))
                    status.text = "${Units.count(list.threads.size, "thread")} · read ${now()} · select one for its stack"
                    strip.updateActionsAsync()
                }, { nothing(it.message ?: it.javaClass.simpleName, Section.THREADS) })
            })
        }
    }

    private fun showFunctions() {
        val f = functions ?: return nothing("Functions not read.", Section.FUNCTIONS)
        if (f.functions.isEmpty()) return nothing(RuntimeCaptions.noFunctions(f.note), Section.FUNCTIONS)
        // The sidekick's note is DTA's sentence: in the line above, not in the mono list.
        text(RuntimeText.functions(FunctionList(f.functions)), emptyList())
        show(TEXT, Section.FUNCTIONS)
        status.text = RuntimeCaptions.functions(f.functions.size, f.functions.count { it.invocable }, now()) + (f.note?.let { " · $it" } ?: "")
    }

    private fun invoke() {
        val invocable = functions?.functions?.filter { it.invocable }.orEmpty()
        if (invocable.isEmpty()) return run { status.text = functions?.note ?: "No function to invoke." }
        val id = Messages.showEditableChooseDialog("Function:", "Invoke", null, invocable.map { it.id }.toTypedArray(), invocable.first().id, null) ?: return
        val args = Messages.showMultilineInputDialog(project, "Arguments, one name=value per line (optional):", "Invoke $id", "", null, null) ?: return
        val map = args.lines().filter { '=' in it }.associate { it.substringBefore('=').trim() to JsonPrimitive(it.substringAfter('=').trim()) }
        scope.launch {
            val result = attempt { decode(InvokeResult.serializer(), call("runtime.invoke", JsonObject(mapOf("id" to JsonPrimitive(id), "args" to JsonObject(map))))) }
            ui.invoke(Runnable {
                status.text = result.fold({ r -> r.error?.let { "$id threw $it" } ?: "$id → ${r.result}" }, { it.message ?: it.javaClass.simpleName })
            })
        }
    }

    private fun <T> showText(op: String, s: KSerializer<T>, render: (T) -> String, actions: List<Pair<String, () -> Unit>> = emptyList(), params: JsonObject = EMPTY_PARAMS) {
        scope.launch {
            val result = attempt { render(decode(s, call(op, params))) }
            ui.invoke(Runnable { text(result.getOrElse { it.message ?: it.javaClass.simpleName }, actions) })
        }
    }

    private fun text(content: String, actions: List<Pair<String, () -> Unit>>) {
        text.text = content
        text.caretPosition = 0
        textActions.removeAll()
        actions.forEach { (label, action) -> textActions.add(ActionLink(label) { action() }) }
        textActions.isVisible = actions.isNotEmpty()
        textActions.revalidate()
        cardShown = TEXT
        cards.show(right, TEXT)
    }

    private fun write(op: String, params: JsonObject, then: () -> Unit) {
        status.text = "Working…"
        scope.launch {
            val result = attempt { call(op, params) }
            ui.invoke(Runnable {
                result.fold({ r -> status.text = (r["change"] as? JsonPrimitive)?.content ?: "Done."; then() }, { status.text = it.message ?: it.javaClass.simpleName })
            })
        }
    }

    private fun <T> decode(s: KSerializer<T>, json: JsonObject): T = DtaJson.decodeFromJsonElement(s, json)

    companion object {
        /**
         * [block]'s result as a [Result]; an error and a timeout are failures, but a cancellation is not an answer: it goes on
         * (a read that the next read cancelled stops, and never shows "was cancelled" as the app's error).
         */
        internal suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
            Result.success(block())
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            Result.failure(e)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

        /** D-122: how often and how many times a just-connected app is read while its answers still change. */
        private const val SETTLE_EVERY_MS = 700L
        private const val SETTLE_MAX_READS = 10

        /** D-270: how long one page read may take, and how deep the items of a page are rendered. */
        private const val READ_TIMEOUT_MS = 10_000L
        private const val PAGE_DEPTH = 4
        internal const val NONE = "none"
        private const val TEXT = "text"
        internal const val ACTIVITIES_CARD = "activities"
        private const val PROPS = "props"
        private const val THREADS = "threads"
        private const val DI = "di"
        private const val MEMORY = "memory"
        private val EMPTY_PARAMS = JsonObject(emptyMap())
    }
}
