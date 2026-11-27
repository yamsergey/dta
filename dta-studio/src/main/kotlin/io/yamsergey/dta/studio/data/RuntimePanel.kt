package io.yamsergey.dta.studio.data

import com.intellij.icons.AllIcons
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
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.rpc.DtaJson
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.studio.ui.CountedTreeRenderer
import io.yamsergey.dta.studio.ui.EmptyState
import io.yamsergey.dta.studio.ui.JsonValueView
import io.yamsergey.dta.studio.ui.NavSplit
import io.yamsergey.dta.studio.ui.StatusLine
import io.yamsergey.dta.studio.ui.StripAction
import io.yamsergey.dta.studio.ui.TabIcons
import io.yamsergey.dta.studio.ui.actionStrip
import io.yamsergey.dta.studio.ui.MonoTable
import io.yamsergey.dta.studio.ui.monoFont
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

private typealias Section = RuntimeSection

/**
 * The Runtime tab (feature 028 US5, redesigned in 075): activities, navigation hosts, ViewModels, functions, memory,
 * threads and DI graphs (035) in a tree; the selected part on the right — a ViewModel's properties edited in
 * place as JSON (feature 031: a preview in the table, the selected value formatted below), a back stack with Navigate… and Back, functions with Invoke…, memory with Run GC.
 */
class RuntimePanel(
    private val project: Project,
    private val scope: CoroutineScope,
    private val ui: (Runnable) -> Unit = { SwingUtilities.invokeLater(it) },
    private val now: () -> String = { java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")) },
    private val call: suspend (String, JsonObject) -> JsonObject,
) : JPanel(BorderLayout()) {
    private data class Item(val section: Section, val label: String, val detail: String = "", val host: NavHostInfo? = null, val vm: ViewModelInfo? = null)

    /** The one statement line above the content: about the section shown, reset whenever another is chosen (075). */
    internal val statusLine: String get() = status.value
    private val status = StatusLine()
    private var counts = RuntimeCounts()
    private var section: Section? = null
    private var item: String? = null
    private val root = DefaultMutableTreeNode()
    private var viewModelsWanted = false
    private val treeModel = DefaultTreeModel(root)
    val tree = Tree(treeModel)
    private val cards = CardLayout()
    private val right = JPanel(cards)
    private val text = JBTextArea().apply { isEditable = false; font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(12f)) }
    private val textActions = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0))

    private var rows: PropertyRows? = null
    private val propsModel = object : AbstractTableModel() {
        override fun getRowCount() = rows?.rows?.size ?: 0
        override fun getColumnCount() = 3
        override fun getColumnName(column: Int) = listOf("Property", "Kind", "Value")[column]
        override fun getValueAt(row: Int, column: Int): Any = rows!!.rows[row].let { listOf((if (it.editable) "✎ " else "") + it.label, it.kind, it.preview)[column] }
        // In the cell only a short scalar (its preview is the whole value); the rest in the viewer below (031).
        override fun isCellEditable(row: Int, column: Int) = column == 2 && rows!!.rows[row].let { it.editable && !rows!!.structured(row) && it.preview == it.value }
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
    }
    /** The selected property's value, readable and editable (feature 031); the whole ViewModel when none is chosen. */
    val valueView = JsonValueView(project)
    /** Threads grouped, in words, with the chosen one's stack (feature 032). */
    val threadsView = ThreadsView()
    /** DI graphs as a tree, the chosen binding's links, its neighbourhood or the whole graph drawn (feature 037). */
    val diView = DiView()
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
                    c.append(o.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    RuntimeCaptions.count(o, counts)
                }
                // What the app holds (a ViewModel, a navigation host) is data: mono.
                is Item -> { c.font = monoFont(UIUtil.getTreeFont().size); c.append(o.label); if (o.detail.isNotEmpty()) c.append("  " + o.detail, SimpleTextAttributes.GRAYED_ATTRIBUTES); "" }
                else -> ""
            }
        }
        tree.addTreeSelectionListener { (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject?.let { open(it) } }
        right.add(sectionState, NONE)
        right.add(JPanel(BorderLayout()).apply {
            add(textActions.apply { border = JBUI.Borders.empty(4, 8) }, BorderLayout.NORTH)
            add(JBScrollPane(text), BorderLayout.CENTER)
        }, TEXT)
        propsTable.toolTipText = "Select a property to see its value. ✎ values: double-click or Edit (JSON: \"text\", 3, true, null, {…})."
        right.add(adaptiveSplitter("dta.runtime.vm.split", 0.4f, JBScrollPane(propsTable), valueView), PROPS)
        right.add(JBScrollPane(activitiesTable), ACTIVITIES_CARD)
        right.add(threadsView, THREADS)
        right.add(diView, DI)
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

    /** Rule 4 and 5: the tab has nothing to read (no DTA in the app): one phrase in place of everything; null brings the tab back. */
    fun showUnavailable(reason: String?) {
        val was = unavailable
        unavailable = reason != null
        unavailableState.text = reason.orEmpty()
        outer.show(shell, if (reason != null) "unavailable" else "body")
        if (reason != null) {
            root.removeAllChildren()
            treeModel.reload()
            counts = RuntimeCounts()
            choose()
        } else if (was && isShowing) load()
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

    /** Feature 048: the ViewModels alive now, asked for from the Timeline; read only for this. */
    fun openViewModels() {
        if (root.childCount == 0) {
            viewModelsWanted = true
            load()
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

    /** Reads activities, navigation hosts, ViewModels and functions again and rebuilds the list; [keep] is the section chosen again afterwards. */
    fun load(keep: Section? = null) {
        // D-103: nothing of the previous app stays; DI, when it was open, is read again for this one.
        val reopenDi = diOpen
        diOpen = false
        diView.clear()
        choose()
        scope.launch {
            val acts = runCatching { decode(RuntimeActivities.serializer(), call("runtime.activities", EMPTY_PARAMS)) }
            val nav = runCatching { decode(NavigationState.serializer(), call("runtime.navigation", EMPTY_PARAMS)) }
            val vms = runCatching { decode(ViewModelList.serializer(), call("runtime.viewmodels", EMPTY_PARAMS)) }
            val fns = runCatching { decode(FunctionList.serializer(), call("runtime.functions", EMPTY_PARAMS)) }
            ui.invoke(Runnable {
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
                navigation = nav.getOrNull()
                viewModelList = vms.getOrNull()
                counts = RuntimeCounts(
                    activities = acts.getOrNull()?.activities?.size, hosts = nav.getOrNull()?.hosts?.size,
                    viewModels = vms.getOrNull()?.viewModels?.size, functions = fns.getOrNull()?.functions?.size,
                    // Threads and the dependency graph are read when opened: no count before.
                    threads = counts.threads, bindings = counts.bindings,
                )
                treeModel.reload()
                for (i in 0 until tree.rowCount) tree.expandRow(i)
                navSplit?.refreshCaption()
                // A read that failed is said once, above the empty state, in the error's own words.
                listOfNotNull(nav.exceptionOrNull(), vms.exceptionOrNull()).firstOrNull()?.message?.let { status.text = it }
                if (viewModelsWanted) {
                    viewModelsWanted = false
                    selectViewModels()
                } else if (reopenDi) {
                    selectSection(Section.DI)
                } else if (keep != null) {
                    selectSection(keep)
                }
            })
        }
    }

    private fun selectSection(s: Section) {
        root.children().asSequence().map { it as DefaultMutableTreeNode }.firstOrNull { it.userObject == s }?.let { tree.selectionPath = javax.swing.tree.TreePath(arrayOf<Any>(root, it)) }
    }

    private var navigation: NavigationState? = null
    private var viewModelList: ViewModelList? = null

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
            Section.MEMORY -> showText("runtime.memory", MemoryState.serializer(), RuntimeText::memory, listOf("Run GC" to { showText("runtime.memory", MemoryState.serializer(), RuntimeText::memory, params = JsonObject(mapOf("gc" to JsonPrimitive(true)))) }))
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
            val result = runCatching { decode(RuntimeActivities.serializer(), call("runtime.activities", EMPTY_PARAMS)) }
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
            val result = runCatching { decode(NavigationState.serializer(), call("runtime.navigation", EMPTY_PARAMS)) }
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
            val result = runCatching { decode(ViewModelList.serializer(), call("runtime.viewmodels", EMPTY_PARAMS)) }
            ui.invoke(Runnable {
                result.fold({ l ->
                    updateCounts(counts.copy(viewModels = l.viewModels.size))
                    if (l.viewModels.isEmpty()) nothing(RuntimeCaptions.noViewModels, Section.VIEWMODELS)
                    else { text(RuntimeText.viewModels(l), emptyList()); status.text = RuntimeCaptions.viewModels(l.viewModels.size, l.viewModels.mapNotNull { it.owner }.distinct().size, now()) }
                }, { nothing(it.message ?: it.javaClass.simpleName, Section.VIEWMODELS) })
            })
        }
    }

    private fun navigate() {
        val target = Messages.showInputDialog(project, "A route (product/42) or a deep link (scheme://…):", "Navigate", null)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val params = mutableMapOf<String, JsonElement>(if ("://" in target) "uri" to JsonPrimitive(target) else "route" to JsonPrimitive(target))
        currentHost?.let { params["host"] = JsonPrimitive(it.id) }
        write("runtime.navigate", JsonObject(params)) { load(keep = Section.NAVIGATION) }
    }

    private fun back() = write("runtime.back", JsonObject(currentHost?.let { mapOf("host" to JsonPrimitive(it.id)) } ?: emptyMap())) { load(keep = Section.NAVIGATION) }

    private fun showViewModel(vm: ViewModelInfo, select: String? = null) {
        currentVm = vm
        rows = PropertyRows(vm)
        propsModel.fireTableDataChanged()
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
        if (i < 0 || i >= r.rows.size) return valueView.show("All properties of ${vm.className.substringAfterLast('.')}", r.whole(), structured = true)
        val label = r.rows[i].label
        valueView.show(r.header(i), r.pretty(i), r.structured(i), onApply = if (!r.rows[i].editable) null else { text ->
            runCatching { r.edit(i, text) }.fold(
                { (op, params) -> write(op, JsonObject(params.mapValues { JsonPrimitive(it.value) })) { reloadViewModels(vm.id, label) } },
                { valueView.refuse(it.message ?: "not JSON") },
            )
        })
    }

    private fun reloadViewModels(selectId: String?, selectRow: String? = null) {
        scope.launch {
            val list = runCatching { decode(ViewModelList.serializer(), call("runtime.viewmodels", EMPTY_PARAMS)) }.getOrNull()
            ui.invoke(Runnable { list?.viewModels?.firstOrNull { it.id == selectId }?.let { v -> val s = status.text; showViewModel(v, selectRow); status.text = s } })
        }
    }

    private fun showDi() {
        show(DI, Section.DI)
        scope.launch {
            val result = runCatching { decode(DiReport.serializer(), call("runtime.di", EMPTY_PARAMS)) }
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
            val result = runCatching { decode(ThreadList.serializer(), call("runtime.threads", EMPTY_PARAMS)) }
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
        cardShown = TEXT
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
        internal const val NONE = "none"
        private const val TEXT = "text"
        internal const val ACTIVITIES_CARD = "activities"
        private const val PROPS = "props"
        private const val THREADS = "threads"
        private const val DI = "di"
        private val EMPTY_PARAMS = JsonObject(emptyMap())
    }
}
