package io.yamsergey.dta.studio.data

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.present.data.PropertyRows
import io.yamsergey.dta.present.data.ReadReasons
import io.yamsergey.dta.present.data.RuntimeText
import io.yamsergey.dta.protocol.data.FunctionList
import io.yamsergey.dta.present.Units
import io.yamsergey.dta.protocol.data.DiReport
import io.yamsergey.dta.protocol.data.InvokeResult
import io.yamsergey.dta.protocol.data.MemoryState
import io.yamsergey.dta.protocol.data.NavHostInfo
import io.yamsergey.dta.protocol.data.NavigationState
import io.yamsergey.dta.protocol.data.RuntimeActivities
import io.yamsergey.dta.protocol.data.ThreadList
import io.yamsergey.dta.protocol.data.ViewModelInfo
import io.yamsergey.dta.protocol.data.ViewModelPart
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.studio.ui.JsonValueView
import io.yamsergey.dta.studio.ui.adaptiveSplitter
import io.yamsergey.dta.present.data.ThreadRows
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.table.AbstractTableModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/**
 * The Runtime tab (feature 028 US5): activities, navigation hosts, ViewModels, functions, memory,
 * threads and DI graphs (035) in a tree; the selected part on the right — a ViewModel's properties edited in
 * place as JSON (feature 031: a preview in the table, the selected value formatted below), a back stack with Navigate… and Back, functions with Invoke…, memory with Run GC.
 */
class RuntimePanel(
    private val project: Project,
    private val scope: CoroutineScope,
    private val ui: (Runnable) -> Unit = { SwingUtilities.invokeLater(it) },
    private val call: suspend (String, JsonObject) -> JsonObject,
) : JPanel(BorderLayout()) {
    private enum class Section(val label: String) { ACTIVITIES("Activities"), NAVIGATION("Navigation"), VIEWMODELS("ViewModels"), FUNCTIONS("Functions"), MEMORY("Memory"), THREADS("Threads"), DI("Dependency injection") }
    private data class Item(val section: Section, val label: String, val detail: String = "", val host: NavHostInfo? = null, val vm: ViewModelInfo? = null) {
        /** A row reads as its label (a data class would print the whole ViewModel with the agents' how text, D-300). */
        override fun toString() = if (detail.isEmpty()) label else "$label  $detail"
    }

    /** The status line's text (what the tests read). */
    internal val statusLine: String get() = status.text
    private val status = JBLabel(" ").apply { foreground = JBColor.GRAY; setCopyable(true) }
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
    /**
     * D-309: a theme switch reaches only what is in the hierarchy. The wide layout keeps the section combo out of it (the narrow one adds it), so
     * it kept the old theme's colours: the panel applies the look and feel to it too. Called from the constructor of the super class, before the fields exist.
     */
    override fun updateUI() {
        super.updateUI()
        @Suppress("SENSELESS_COMPARISON")
        if (sectionCombo != null) javax.swing.SwingUtilities.updateComponentTreeUI(sectionCombo)
    }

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
        override fun isCellEditable(row: Int, column: Int) = column == 2 && rows!!.rows[row].let { it.editable && !rows!!.structured(row) && it.preview == it.value }
        override fun setValueAt(value: Any?, row: Int, column: Int) {
            val (op, params) = runCatching { rows!!.edit(row, value?.toString() ?: "") }.getOrElse { status.text = it.message; return }
            val keep = rows!!.rows[row].label
            write(op, JsonObject(params.mapValues { JsonPrimitive(it.value) })) { reloadViewModels(currentVm?.id, keep) }
        }
    }
    val propsTable = JBTable(propsModel).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        // The value preview gets the room; name and kind stay narrow.
        listOf(30, 12, 58).forEachIndexed { i, w -> columnModel.getColumn(i).preferredWidth = w * 10 }
    }
    /** The selected property's value, readable and editable (feature 031); the whole ViewModel when none is chosen. */
    val valueView = JsonValueView(project)
    /** Threads grouped, in words, with the chosen one's stack (feature 032). */
    val threadsView = ThreadsView { showThreads() }
    /** DI graphs as a tree, the chosen binding's links, its neighbourhood or the whole graph drawn (feature 037). */
    val diView = DiView { showDi() }
    /** Heap snapshots by class, their comparison, instances and fields (feature 074); opening it takes no snapshot. */
    val memoryPanel = MemoryPanel(project, scope, ui, openView = { target, ref -> openLinked(target, ref) }, call = call)
    private var currentVm: ViewModelInfo? = null
    private var currentHost: NavHostInfo? = null
    private var functions: FunctionList? = null
    private val body = JPanel(BorderLayout())
    private val splitter = JBSplitter(false, "dta.runtime.split", 0.28f)
    private val sectionCombo = javax.swing.JComboBox(Section.entries.toTypedArray())
    internal val sectionBox: javax.swing.JComboBox<*> get() = sectionCombo
    private var syncingCombo = false
    private var narrow = false

    init {
        add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(6, 12)
            add(JButton("Refresh").apply { addActionListener { load() } }, BorderLayout.WEST)
            add(status.apply { border = JBUI.Borders.emptyLeft(8) }, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(t: javax.swing.JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                when (val o = (value as? DefaultMutableTreeNode)?.userObject) {
                    is Section -> {
                        // D-192: a section name wider than the pane ends in "…" (the tooltip has it whole), never a hard cut.
                        val m = t.getFontMetrics(font.deriveFont(java.awt.Font.BOLD))
                        val x = ((value as? DefaultMutableTreeNode)?.level ?: 1).let { (it - (if (t.isRootVisible) 0 else 1)) * (((t.ui as? javax.swing.plaf.basic.BasicTreeUI)?.leftChildIndent ?: 0) + ((t.ui as? javax.swing.plaf.basic.BasicTreeUI)?.rightChildIndent ?: 0)) } + JBUI.scale(20)
                        val room = io.yamsergey.dta.studio.ui.VisibleWidth.of(t) - x - JBUI.scale(24)
                        append(if (room <= 0 || m.stringWidth(o.label) <= room) o.label else io.yamsergey.dta.studio.ui.ClassNameFit.end(o.label, { m.stringWidth(it) }, room), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    }
                    is Item -> {
                        val labelMetrics = t.getFontMetrics(font)
                        val labelX = (((value as? DefaultMutableTreeNode)?.level ?: 1) - (if (t.isRootVisible) 0 else 1)) *
                            (((t.ui as? javax.swing.plaf.basic.BasicTreeUI)?.leftChildIndent ?: 0) + ((t.ui as? javax.swing.plaf.basic.BasicTreeUI)?.rightChildIndent ?: 0)) + JBUI.scale(20)
                        val labelRoom = io.yamsergey.dta.studio.ui.VisibleWidth.of(t) - labelX - JBUI.scale(24)
                        // D-139: the name itself wider than the pane: an ellipsis inside it (the tooltip has the whole), no detail; never a clip.
                        val wholeLabel = labelRoom <= 0 || labelMetrics.stringWidth(o.label) <= labelRoom
                        append(if (wholeLabel) o.label else io.yamsergey.dta.studio.ui.ClassNameFit.end(o.label, { labelMetrics.stringWidth(it) }, labelRoom))
                        if (wholeLabel && o.detail.isNotEmpty()) {
                            // Truncation rules, rule 4: the name stays whole, the secondary text ends in … at the room that is left.
                            val metrics = t.getFontMetrics(font)
                            // Never ask the tree for row geometry here: the tree asks this renderer for it. The indent comes from the depth.
                            val ui = t.ui as? javax.swing.plaf.basic.BasicTreeUI
                            val level = (value as? DefaultMutableTreeNode)?.level ?: 1
                            val x = ((level - (if (t.isRootVisible) 0 else 1)) * ((ui?.leftChildIndent ?: 0) + (ui?.rightChildIndent ?: 0))) + JBUI.scale(20)
                            val room = io.yamsergey.dta.studio.ui.VisibleWidth.of(t) - x - metrics.stringWidth(o.label) - JBUI.scale(24)
                            append(io.yamsergey.dta.studio.ui.ClassNameFit.end("  " + o.detail, { metrics.stringWidth(it) }, room.coerceAtLeast(metrics.stringWidth("  …"))), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        }
                    }
                }
            }
        }
        tree.addTreeSelectionListener { (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject?.let { open(it) } }
        right.add(JBLabel(CHOOSE_PART).apply { border = JBUI.Borders.empty(12); foreground = JBColor.GRAY }, EMPTY)
        right.add(JPanel(BorderLayout()).apply {
            add(textActions.apply { border = JBUI.Borders.empty(4, 8) }, BorderLayout.NORTH)
            add(JBScrollPane(text), BorderLayout.CENTER)
        }, TEXT)
        propsTable.toolTipText = "Choose a property to see its value. ✎ values: double-click or Edit (JSON: \"text\", 3, true, null, {…})."
        right.add(adaptiveSplitter("dta.runtime.vm.split", 0.4f, JBScrollPane(propsTable), valueView), PROPS)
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
        body.add(splitter, BorderLayout.CENTER)
        add(body, BorderLayout.CENTER)
        // D-192: the navigator never gets narrower than its section names need (it was ~130 px at 900 px, "Dependency inj" cut).
        splitter.firstComponent = object : JBScrollPane(tree) {
            override fun getMinimumSize() = java.awt.Dimension(JBUI.scale(150), super.getMinimumSize().height)
        }
        splitter.setHonorComponentsMinimumSize(true)
        splitter.secondComponent = right
        sectionCombo.name = "runtime.sections"
        // D-309: colours are read when the row paints, from the theme now (the list a combo hands over keeps the colours of the theme it was made in).
        sectionCombo.renderer = javax.swing.ListCellRenderer { _, value, index, selected, _ ->
            JBLabel((value as? Section)?.label ?: "").apply {
                border = JBUI.Borders.empty(2, 6)
                if (index < 0) {
                    isOpaque = false
                    foreground = javax.swing.UIManager.getColor("ComboBox.foreground") ?: com.intellij.util.ui.UIUtil.getLabelForeground()
                } else {
                    isOpaque = true
                    background = com.intellij.util.ui.UIUtil.getListBackground(selected, true)
                    foreground = com.intellij.util.ui.UIUtil.getListForeground(selected, true)
                }
            }
        }
        sectionCombo.addActionListener { if (!syncingCombo) (sectionCombo.selectedItem as? Section)?.let { selectSection(it) } }
        tree.addTreeSelectionListener {
            val o = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject
            val section = (o as? Section) ?: (o as? Item)?.section
            if (section != null && sectionCombo.selectedItem != section) { syncingCombo = true; sectionCombo.selectedItem = section; syncingCombo = false }
        }
        addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) = layoutFor(width in 1 until NARROW)
        })
    }

    /** Wide: the sections beside the view. Narrow (< 700 px): one combo above the view, the connection state stays (round-2 tab rules). */
    private fun layoutFor(isNarrow: Boolean) {
        if (isNarrow == narrow) return
        narrow = isNarrow
        body.removeAll()
        if (isNarrow) {
            splitter.secondComponent = null
            body.add(JPanel(BorderLayout()).apply {
                add(JPanel(BorderLayout()).apply { border = JBUI.Borders.empty(2, 8); add(sectionCombo, BorderLayout.CENTER) }, BorderLayout.NORTH)
                add(right, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
        } else {
            splitter.secondComponent = right
            body.add(splitter, BorderLayout.CENTER)
        }
        body.revalidate(); body.repaint()
    }

    private fun selectSection(section: Section) {
        val node = root.children().asSequence().map { it as DefaultMutableTreeNode }.firstOrNull { it.userObject == section } ?: return
        tree.selectionPath = javax.swing.tree.TreePath(arrayOf<Any>(root, node))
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

    /** What one read of the app found; equal answers are equal reads (the settle rule compares them). */
    private data class Snapshot(val nav: Result<NavigationState>, val vms: Result<ViewModelList>, val fns: Result<FunctionList>)

    private suspend fun read() = Snapshot(
        runCatching { decode(NavigationState.serializer(), call("runtime.navigation", EMPTY_PARAMS)) },
        runCatching { decode(ViewModelList.serializer(), call("runtime.viewmodels", EMPTY_PARAMS)) },
        runCatching { decode(FunctionList.serializer(), call("runtime.functions", EMPTY_PARAMS)) },
    )

    private var reading: kotlinx.coroutines.Job? = null

    /** Reads navigation hosts, ViewModels and functions again and rebuilds the tree. */
    fun load() = start(settle = false)

    /**
     * D-122: for an app that has just connected or been chosen: its first answers are partial (the screen is not up), so it reads
     * again until two answers in a row agree. A later load supersedes this one.
     */
    fun loadSettled() = start(settle = true)

    private fun start(settle: Boolean) {
        // D-103: nothing of the previous app stays; DI, when it was open, is read again for this one.
        val reopenDi = diOpen
        diOpen = false
        diView.clear()
        cards.show(right, EMPTY)
        reading?.cancel()
        reading = scope.launch {
            if (settle) settle(::read, { show(it, reopenDi) }, everyMs = SETTLE_EVERY_MS, maxReads = SETTLE_MAX_READS, same = { a, b -> a.toComparable() == b.toComparable() })
            else show(read(), reopenDi)
        }
    }

    /** Failures compare by their message, not by identity. */
    private fun Snapshot.toComparable() = Triple(
        nav.getOrNull() ?: nav.exceptionOrNull()?.message,
        vms.getOrNull() ?: vms.exceptionOrNull()?.message,
        fns.getOrNull() ?: fns.exceptionOrNull()?.message,
    )

    private fun show(s: Snapshot, reopenDi: Boolean) {
        val nav = s.nav; val vms = s.vms; val fns = s.fns
        ui.invoke(Runnable {
            // D-296: the ViewModel and property chosen stay chosen when the ViewModel is still there. Taken from what is chosen now, at every
            // read (a settling reload shows several times: each keeps what the one before selected again).
            val chosen = ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Item)?.vm
            val kept = chosen?.takeIf { currentVm != null && rows != null }?.let { Kept(it, rows, propsTable.selectedRow.takeIf { r -> r >= 0 }?.let { r -> rows?.rows?.getOrNull(r)?.label }) }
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
            treeModel.reload()
            for (i in 0 until tree.rowCount) tree.expandRow(i)
            status.text = listOfNotNull(nav.exceptionOrNull(), vms.exceptionOrNull()).firstOrNull()?.message
                ?: (nav.getOrNull()?.completeness.orEmpty() + vms.getOrNull()?.completeness.orEmpty()).firstOrNull()?.reason
                ?: "${Units.count(nav.getOrNull()?.hosts?.size ?: 0, "navigation host")}, ${Units.count(vms.getOrNull()?.viewModels?.size ?: 0, "ViewModel")}."
            val again = kept?.let { k -> vms.getOrNull()?.viewModels?.firstOrNull { it.id == k.vm.id } }
            if (kept != null && again == null && vms.isSuccess) {
                status.text = "The ViewModel ${kept.vm.className.substringAfterLast('.')} (${kept.vm.id}) is no longer there."
            }
            if (viewModelsWanted) {
                viewModelsWanted = false
                selectViewModels()
            } else if (kept != null && again != null) {
                val node = root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.first { (it.userObject as? Item)?.vm?.id == again.id }
                tree.selectionPath = javax.swing.tree.TreePath(node.path)
                kept.rows?.let { old -> showViewModel(again, kept.row, adopt = old) }
                status.text = "${again.className} · ${again.id}" + (again.owner?.let { " · $it" } ?: "")
            } else if (reopenDi) {
                root.children().asSequence().map { it as DefaultMutableTreeNode }.firstOrNull { it.userObject == Section.DI }?.let { tree.selectionPath = javax.swing.tree.TreePath(arrayOf<Any>(root, it)) }
            }
        })
    }

    /** Whether the DI section is the one open (so a new app's DI is read again). */
    private var diOpen = false

    private fun open(o: Any) {
        // D-302: the status line belongs to what is shown; a section starts blank and says its own once it has something to say.
        if (o is Section) status.text = " "
        currentHost = null
        diOpen = o == Section.DI
        when (o) {
            Section.ACTIVITIES -> showText("runtime.activities", RuntimeActivities.serializer(), RuntimeText::activities)
            Section.MEMORY -> { status.text = " "; cards.show(right, MEMORY); memoryPanel.load() }
            Section.THREADS -> showThreads()
            Section.DI -> showDi()
            Section.FUNCTIONS -> showFunctions()
            Section.NAVIGATION -> showText("runtime.navigation", NavigationState.serializer(), RuntimeText::navigation, navActions())
            Section.VIEWMODELS -> showText("runtime.viewmodels", ViewModelList.serializer(), { RuntimeText.viewModels(it, forPlugin = true) { vmId, i -> pagedByVm[vmId]?.paged(i) } })
            is Item -> when {
                o.vm != null -> showViewModel(o.vm)
                o.host != null -> { currentHost = o.host; text(RuntimeText.navigation(NavigationState(listOf(o.host))), navActions()) }
            }
        }
    }

    private fun navActions(): List<Pair<String, () -> Unit>> = listOf(
        "Navigate…" to {
            val target = Messages.showInputDialog(project, "A route (product/42) or a deep link (scheme://…):", "Navigate", null)?.trim()?.takeIf { it.isNotEmpty() }
            if (target != null) {
                val params = mutableMapOf<String, JsonElement>(if ("://" in target) "uri" to JsonPrimitive(target) else "route" to JsonPrimitive(target))
                currentHost?.let { params["host"] = JsonPrimitive(it.id) }
                write("runtime.navigate", JsonObject(params)) { load() }
            }
        },
        "Back" to { write("runtime.back", JsonObject(currentHost?.let { mapOf("host" to JsonPrimitive(it.id)) } ?: emptyMap())) { load() } },
    )

    /** The ViewModel (and its rows, with the pages read) chosen when a read of the app began. */
    private class Kept(val vm: ViewModelInfo, val rows: PropertyRows?, val row: String?)

    /** What was read of each ViewModel's cut lists, for the section's summary (D-303). */
    private val pagedByVm = HashMap<String, PropertyRows>()

    private fun showViewModel(vm: ViewModelInfo, select: String? = null, adopt: PropertyRows? = null) {
        currentVm = vm
        rows = PropertyRows(vm).also { fresh -> adopt?.let(fresh::adopt); pagedByVm[vm.id] = fresh }
        propsModel.fireTableDataChanged()
        val row = rows!!.rows.indexOfFirst { it.label == select }
        if (row >= 0) propsTable.setRowSelectionInterval(row, row) else showValue()
        cards.show(right, PROPS)
        status.text = "${vm.className} · ${vm.id}" + (vm.owner?.let { " · $it" } ?: "")
    }

    /** The viewer follows the table: the selected property, or the whole ViewModel. */
    private fun showValue() {
        val r = rows ?: return
        val vm = currentVm ?: return
        val i = propsTable.selectedRow
        if (i < 0 || i >= r.rows.size) return valueView.show("All properties of ${vm.className.substringAfterLast('.')}", r.whole(), structured = true, totals = r.wholeTotals())
        val label = r.rows[i].label
        valueView.show(r.header(i), r.pretty(i), r.structured(i), paged = r.paged(i), onRead = { cut -> readMore(r, i, cut) }, onApply = if (!r.rows[i].editable) null else { text ->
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
        showing(paged)?.let { valueView.refresh(r.header(i), r.pretty(i)) }
        scope.launch {
            val params = JsonObject(mapOf(
                "part" to JsonPrimitive(request.part), "offset" to JsonPrimitive(request.offset), "limit" to JsonPrimitive(request.limit), "depth" to JsonPrimitive(PAGE_DEPTH),
            ))
            val result = runCatching { kotlinx.coroutines.withTimeout(READ_TIMEOUT_MS) { decode(ViewModelPart.serializer(), call("runtime.viewmodel", params)) } }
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
                rows?.let { now -> val row = propsTable.selectedRow; if (row >= 0 && now.paged(row) === paged) valueView.refresh(now.header(row), now.pretty(row)) }
            })
        }
    }

    /** Unit when [paged] is the value the viewer shows now (the person may have chosen another meanwhile, or the panel read again). */
    private fun showing(paged: io.yamsergey.dta.present.data.PagedValue): Unit? = rows?.let { r -> propsTable.selectedRow.takeIf { it >= 0 && r.paged(it) === paged } }?.let { Unit }

    private fun reloadViewModels(selectId: String?, selectRow: String? = null) {
        scope.launch {
            val list = runCatching { decode(ViewModelList.serializer(), call("runtime.viewmodels", EMPTY_PARAMS)) }.getOrNull()
            ui.invoke(Runnable { list?.viewModels?.firstOrNull { it.id == selectId }?.let { v -> val s = status.text; showViewModel(v, selectRow); status.text = s } })
        }
    }

    private fun showDi() {
        cards.show(right, DI)
        scope.launch {
            val result = runCatching { decode(DiReport.serializer(), call("runtime.di", EMPTY_PARAMS)) }
            ui.invoke(Runnable { result.fold({ r -> diView.show(r); status.text = diView.summary }, { status.text = it.message ?: it.javaClass.simpleName }) })
        }
    }

    private fun showThreads() {
        cards.show(right, THREADS)
        scope.launch {
            val result = runCatching { decode(ThreadList.serializer(), call("runtime.threads", EMPTY_PARAMS)) }
            ui.invoke(Runnable {
                result.fold({ list -> threadsView.show(ThreadRows(list), RuntimeText.threads(list)); status.text = "${Units.count(list.threads.size, "thread")}." }, { status.text = it.message ?: it.javaClass.simpleName })
            })
        }
    }

    private fun showFunctions() {
        val f = functions
        text(f?.let(RuntimeText::functions) ?: "Functions not read.", listOf("Invoke…" to { invoke() }))
    }

    private fun invoke() {
        val invocable = functions?.functions?.filter { it.invocable }.orEmpty()
        if (invocable.isEmpty()) return run { status.text = functions?.note ?: "No function to invoke." }
        val id = Messages.showEditableChooseDialog("Function:", "Invoke", null, invocable.map { it.id }.toTypedArray(), invocable.first().id, null) ?: return
        val args = Messages.showMultilineInputDialog(project, "Arguments, one name=value per line (optional):", "Invoke $id", "", null, null) ?: return
        val map = args.lines().filter { '=' in it }.associate { it.substringBefore('=').trim() to JsonPrimitive(it.substringAfter('=').trim()) }
        scope.launch {
            val result = runCatching { decode(InvokeResult.serializer(), call("runtime.invoke", JsonObject(mapOf("id" to JsonPrimitive(id), "args" to JsonObject(map))))) }
            ui.invoke(Runnable {
                status.text = result.fold({ r -> r.error?.let { "$id threw $it" } ?: "$id → ${r.result}" }, { it.message ?: it.javaClass.simpleName })
            })
        }
    }

    private fun <T> showText(op: String, s: KSerializer<T>, render: (T) -> String, actions: List<Pair<String, () -> Unit>> = emptyList(), params: JsonObject = EMPTY_PARAMS) {
        scope.launch {
            val result = runCatching { render(decode(s, call(op, params))) }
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
        cards.show(right, TEXT)
    }

    private fun write(op: String, params: JsonObject, then: () -> Unit) {
        status.text = "Working…"
        scope.launch {
            val result = runCatching { call(op, params) }
            ui.invoke(Runnable {
                result.fold({ r -> status.text = (r["change"] as? JsonPrimitive)?.content ?: "Done."; then() }, { status.text = it.message ?: it.javaClass.simpleName })
            })
        }
    }

    private fun <T> decode(s: KSerializer<T>, json: JsonObject): T = DtaJson.decodeFromJsonElement(s, json)

    companion object {
        /** D-122: how often and how many times a just-connected app is read while its answers still change. */
        private const val SETTLE_EVERY_MS = 700L
        private const val SETTLE_MAX_READS = 10

        /** D-270: how long one page read may take, and how deep the items of a page are rendered. */
        private const val READ_TIMEOUT_MS = 10_000L
        private const val PAGE_DEPTH = 4
        private const val EMPTY = "empty"

        /** D-278: the chooser is on the left when wide and a combo box above when narrow, so the sentence names no side. */
        internal const val CHOOSE_PART = "Choose a part of the running app."
        private const val TEXT = "text"
        private const val PROPS = "props"
        private const val THREADS = "threads"
        private const val DI = "di"
        private const val MEMORY = "memory"
        /** Below this width the sections are a combo above the view, not a list beside it (round-2 tab rules). */
        private const val NARROW = 700
        private val EMPTY_PARAMS = JsonObject(emptyMap())
    }
}
