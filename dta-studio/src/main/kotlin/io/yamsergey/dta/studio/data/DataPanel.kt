package io.yamsergey.dta.studio.data

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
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
import io.yamsergey.dta.present.Units
import io.yamsergey.dta.present.data.DataBrowser
import io.yamsergey.dta.present.data.DataNode
import io.yamsergey.dta.present.data.DataNodeKind
import io.yamsergey.dta.present.data.DataText
import io.yamsergey.dta.present.data.PrefsGrid
import io.yamsergey.dta.present.data.RowGrid
import io.yamsergey.dta.present.network.DataTrees
import io.yamsergey.dta.protocol.data.DbSchema
import io.yamsergey.dta.protocol.data.FileContent
import io.yamsergey.dta.protocol.data.FileListing
import io.yamsergey.dta.protocol.data.PrefType
import io.yamsergey.dta.protocol.data.PrefsContent
import io.yamsergey.dta.protocol.data.ProtoContent
import io.yamsergey.dta.protocol.data.QueryPage
import io.yamsergey.dta.protocol.data.SqlKind
import io.yamsergey.dta.protocol.data.SqlStatements
import io.yamsergey.dta.protocol.data.StoreList
import io.yamsergey.dta.protocol.rpc.DtaJson
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.studio.ui.StatusLine
import io.yamsergey.dta.studio.ui.CountedTreeRenderer
import io.yamsergey.dta.studio.ui.EmptyState
import io.yamsergey.dta.studio.ui.NavSplit
import io.yamsergey.dta.studio.ui.StripAction
import io.yamsergey.dta.studio.ui.TabIcons
import io.yamsergey.dta.studio.ui.actionStrip
import io.yamsergey.dta.studio.ui.MonoTable
import io.yamsergey.dta.studio.ui.TableWidths
import io.yamsergey.dta.studio.ui.monoFont
import io.yamsergey.dta.studio.network.BodyEditor
import io.yamsergey.dta.studio.network.BodyTree
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.BorderLayout
import java.awt.CardLayout
import java.io.File
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeWillExpandListener
import javax.swing.table.AbstractTableModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/**
 * The Data tab (feature 027 US6, redesigned in 075): the app's stores in a tree — databases with their tables,
 * preferences, DataStore, files — and the selected one on the right: a table grid edited in
 * place with a SQL line, a preferences grid, a Proto DataStore message, a folder or a file. The actions are a
 * vertical icon strip at the left; below 700 px the tree is one combo. [call] runs one `data.*` operation for
 * the chosen device and app and returns its result; [now] says the time of a read ("10:58:12").
 */
class DataPanel(
    private val project: Project,
    private val scope: CoroutineScope,
    private val ui: (Runnable) -> Unit = { SwingUtilities.invokeLater(it) },
    private val now: () -> String = { java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")) },
    private val call: suspend (String, JsonObject) -> JsonObject,
) : JPanel(BorderLayout()) {
    private val status = StatusLine()
    internal val statusLine: String get() = status.value
    private val root = DefaultMutableTreeNode("Data")
    private val treeModel = DefaultTreeModel(root)
    val tree = object : Tree(treeModel) {
        /** A name the pane cuts has its whole text in the tooltip. */
        override fun getToolTipText(e: java.awt.event.MouseEvent): String? =
            ((getPathForLocation(e.x, e.y)?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? DataNode)?.label
    }.also { javax.swing.ToolTipManager.sharedInstance().registerComponent(it) }
    private val cards = CardLayout()
    private val right = JPanel(cards)

    private var card = DataCard.EMPTY
    // A plain Font, not the UI resource the helper returns: a look-and-feel update replaces a resource font, and the title went regular.
    private val titleLabel = JBLabel(" ").apply { font = monoFont(style = java.awt.Font.BOLD).deriveFont(java.awt.Font.BOLD) }
    internal val titleFont: java.awt.Font get() = titleLabel.font
    private val factsLabel = JBLabel(" ").apply { foreground = JBColor.GRAY }
    /** The store and table the content shows, as "notes.db › notes" (what the combo shows too). */
    val titleLine: String get() = titleLabel.text.trim()
    /** What the content holds and when it was read ("3 columns · 2 rows · read 10:58:12"). */
    val factsLine: String get() = factsLabel.text.trim()
    val emptyState = EmptyState("Select a store to see its contents.")
    val unavailableState = EmptyState()
    private val outer = CardLayout()
    private val shell = JPanel(outer)
    private val body = JPanel(BorderLayout())
    /** False while the tab says the app has no DTA (one empty state in place of everything). */
    val bodyShown: Boolean get() = !unavailable
    private var unavailable = false
    private var navSplit: NavSplit? = null
    /** True while the tree is the combo above the content (the window is under 700 px). */
    val narrow: Boolean get() = navSplit?.narrow == true
    val navComboText: String get() = navSplit?.comboText.orEmpty()

    // table
    private val sql = JBTextArea(1, 60).apply { lineWrap = false; font = monoFont(); emptyText.text = "SQL — Ctrl+Enter runs it" }
    private var grid: RowGrid? = null
    private var gridStore: String? = null
    private var gridTable: String? = null
    private var queryPage: QueryPage? = null
    private var consoleQuery: String? = null
    private val gridModel = object : AbstractTableModel() {
        // The last action wins: a custom query's result while there is one, else the open table's page.
        private val shownGrid: RowGrid? get() = if (consoleQuery != null) null else grid
        override fun getRowCount() = shownGrid?.rowCount ?: queryPage?.rows?.size ?: 0
        override fun getColumnCount() = shownGrid?.columns?.size ?: queryPage?.columns?.size ?: 0
        override fun getColumnName(column: Int) = shownGrid?.columns?.get(column) ?: queryPage?.columns?.get(column) ?: ""
        override fun getValueAt(row: Int, column: Int): Any = shownGrid?.text(row, column) ?: DataText.cell(queryPage!!.rows[row][column])
        override fun isCellEditable(row: Int, column: Int) = consoleQuery == null && grid?.editable != null
        override fun setValueAt(value: Any?, row: Int, column: Int) {
            val g = grid ?: return
            val statement = runCatching { g.update(row, column, value?.toString() ?: "") }.getOrElse { status.text = it.message; return }
            exec(gridStore!!, statement) { reloadPage() }
        }
    }
    val table = MonoTable(gridModel).apply { setSelectionMode(ListSelectionModel.SINGLE_SELECTION); autoResizeMode = JBTable.AUTO_RESIZE_OFF; emptyText.text = "No rows"; font = monoFont(); rowHeight = JBUI.scale(25) }
    private val gridWidths = TableWidths(table) { texts(table) }
    private val pageLabel = JBLabel(" ").apply { foreground = JBColor.GRAY }
    private var pageTotal: Int? = null
    private var offset = 0

    // preferences
    private var prefs: PrefsGrid? = null
    private var prefsStore: String? = null
    private val prefsModel = object : AbstractTableModel() {
        override fun getRowCount() = prefs?.entries?.size ?: 0
        override fun getColumnCount() = 3
        override fun getColumnName(column: Int) = listOf("Key", "Type", "Value")[column]
        override fun getValueAt(row: Int, column: Int): Any = prefs!!.row(row)[column]
        override fun isCellEditable(row: Int, column: Int) = column == 2
        override fun setValueAt(value: Any?, row: Int, column: Int) {
            val (key, text, type) = runCatching { prefs!!.edit(row, value?.toString() ?: "") }.getOrElse { status.text = it.message; return }
            setPref(prefsStore!!, key, text, type)
        }
    }
    val prefsTable = MonoTable(prefsModel).apply { setSelectionMode(ListSelectionModel.SINGLE_SELECTION); emptyText.text = "No keys"; font = monoFont(); rowHeight = JBUI.scale(25) }

    // proto, files
    private val protoType = ComboBox<String>().apply { isEditable = true; toolTipText = "A message type of the app's protobuf schemas (Schemas tab), to decode with names" }
    private val protoContent = JPanel(BorderLayout())
    private var protoStore: String? = null
    private var protoJson: String? = null
    private val folderModel = FolderModel()

    private class FolderModel : AbstractTableModel() {
        var listing: FileListing? = null
        override fun getRowCount() = listing?.entries?.size ?: 0
        override fun getColumnCount() = 3
        override fun getColumnName(column: Int) = listOf("Name", "Size", "Modified")[column]
        override fun getValueAt(row: Int, column: Int): Any = listing!!.entries[row].let { e ->
            listOf(if (e.dir) e.name + "/" else e.name, if (e.dir) Units.count(e.children ?: 0, "entry", "entries") else Units.bytes(e.sizeBytes), if (e.modifiedMs > 0) java.time.Instant.ofEpochMilli(e.modifiedMs).toString().replace('T', ' ').take(19) else "")[column]
        }
    }

    val folderTable = MonoTable(folderModel).apply { setSelectionMode(ListSelectionModel.SINGLE_SELECTION); font = monoFont(); rowHeight = JBUI.scale(25) }
    private val prefsWidths = TableWidths(prefsTable) { texts(prefsTable) }
    private val folderWidths = TableWidths(folderTable) { texts(folderTable) }

    /** The cells a table shows as text, the first rows: what its columns are sized to (079). */
    private fun texts(t: JBTable) = (0 until minOf(t.rowCount, io.yamsergey.dta.present.data.ColumnWidths.MAX_ROWS)).map { r -> (0 until t.columnCount).map { c -> t.getValueAt(r, c).toString().replace('\n', ' ') } }
    private var folderPath: String? = null
    private val fileContent = JPanel(BorderLayout())
    private val editor by lazy { BodyEditor(project) }
    private var filePath: String? = null

    private val strip = actionStrip(
        "DtaData", this,
        stripAction(DataAction.READ, TabIcons.refresh) { reread() },
        stripAction(DataAction.RUN, TabIcons.run) { runConsole() },
        stripAction(DataAction.PREV, AllIcons.Actions.Back, enabled = { offset > 0 }) { offset = maxOf(0, offset - PAGE); reloadPage() },
        stripAction(DataAction.NEXT, AllIcons.Actions.Forward, enabled = { pageTotal?.let { offset + PAGE < it } ?: false }) { nextPage() },
        com.intellij.openapi.actionSystem.Separator.getInstance(),
        stripAction(DataAction.ADD, TabIcons.plus) { add() },
        stripAction(DataAction.DELETE, TabIcons.minus) { remove() },
        stripAction(DataAction.UPLOAD, AllIcons.Actions.Upload) { upload() },
        stripAction(DataAction.EDIT, AllIcons.Actions.Edit) { editProto() },
        stripAction(DataAction.SAVE, TabIcons.export) { save() },
    )

    private fun stripAction(a: DataAction, icon: javax.swing.Icon, enabled: () -> Boolean = { true }, run: () -> Unit) =
        StripAction(icon, { card.label(a) }, enabled, run)

    /** The strip's tooltips now, in order (what the tests and the screen reader see). */
    val stripTexts: List<String> get() = card.shown().map { it.second }

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.rowHeight = JBUI.scale(25)
        tree.cellRenderer = object : CountedTreeRenderer() {
            override fun customize(c: ColoredTreeCellRenderer, value: Any?): String {
                val node = (value as? DefaultMutableTreeNode)?.userObject as? DataNode ?: run { c.append(value.toString()); return "" }
                val group = node.kind == DataNodeKind.GROUP
                c.icon = iconOf(node)
                // The app's names are mono; the group heads are DTA's words (rule 3).
                c.font = if (group) UIUtil.getTreeFont() else monoFont(UIUtil.getTreeFont().size)
                val shown = io.yamsergey.dta.studio.ui.TreeRowFit.run { fit(tree, node.label, c.font, room(tree, value, if (group) c.font.deriveFont(java.awt.Font.BOLD) else c.font, node.count)) }
                c.append(shown, if (group) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                return node.count
            }
        }
        tree.addTreeSelectionListener { (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.let { open(it) } }
        tree.addTreeWillExpandListener(object : TreeWillExpandListener {
            override fun treeWillExpand(event: TreeExpansionEvent) { (event.path.lastPathComponent as? DefaultMutableTreeNode)?.let { expand(it) } }
            override fun treeWillCollapse(event: TreeExpansionEvent) = Unit
        })
        right.add(emptyState, EMPTY)
        right.add(tableCard(), TABLE)
        right.add(prefsCard(), PREFS)
        right.add(protoCard(), PROTO)
        right.add(folderCard(), FOLDER)
        right.add(fileCard(), FILE)
        val content = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout(JBUI.scale(10), 0)).apply {
                border = JBUI.Borders.empty(6, 10, 2, 10)
                add(titleLabel, BorderLayout.WEST)
                add(factsLabel, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(right, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(2, 10, 4, 10)
                add(status.label, BorderLayout.CENTER)
                add(pageLabel, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }
        navSplit = NavSplit(tree, content, { titleLabel.text.trim().ifEmpty { "Choose a store" } }, "dta.data.split", 0.28f, mono = true)
        body.add(strip.component, BorderLayout.WEST)
        body.add(navSplit, BorderLayout.CENTER)
        shell.add(body, "body")
        shell.add(unavailableState, "unavailable")
        add(shell, BorderLayout.CENTER)
    }

    /** Rule 4 and 5: the tab has nothing to read (no DTA in the app): one phrase in place of everything; null brings the tab back. */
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
        // What comes back is read by whoever shows the tab (D-122).
        if (reason != null) load0Clear()
    }

    // In the narrow tab the combo says the store; the title line keeps the facts only (it would say it twice).
    override fun doLayout() {
        titleLabel.isVisible = navSplit?.narrow != true
        super.doLayout()
    }

    private fun load0Clear() {
        root.removeAllChildren()
        treeModel.reload()
        showCard(DataCard.EMPTY, EMPTY, "", "")
    }

    private fun iconOf(node: DataNode): javax.swing.Icon = when (node.kind) {
        DataNodeKind.GROUP -> when (node.label) { "Databases" -> TabIcons.db; "Preferences" -> TabIcons.prefs; "DataStore" -> TabIcons.store; else -> TabIcons.folder }
        DataNodeKind.DATABASE, DataNodeKind.PREFS, DataNodeKind.PROTO, DataNodeKind.FILE -> TabIcons.file
        DataNodeKind.TABLE -> TabIcons.table
        DataNodeKind.FOLDER -> TabIcons.folder
    }

    /** Shows [key]'s card and what it says above (the title and the facts) and below (the line stays what the opener sets). */
    private fun showCard(c: DataCard, key: String, title: String, facts: String) {
        card = c
        titleLabel.text = title.ifEmpty { " " }
        factsLabel.text = facts.ifEmpty { " " }
        cards.show(right, key)
        navSplit?.refreshCaption()
        navSplit?.close()
        strip.updateActionsAsync()
    }

    private fun tableCard() = JPanel(BorderLayout()).apply {
        sql.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                if (e.keyCode == java.awt.event.KeyEvent.VK_ENTER && (e.isControlDown || e.isMetaDown)) { e.consume(); runConsole() }
            }
        })
        add(JBScrollPane(sql).apply { border = JBUI.Borders.empty(0, 10, 4, 10) }, BorderLayout.NORTH)
        add(JBScrollPane(table), BorderLayout.CENTER)
    }

    private fun prefsCard() = JPanel(BorderLayout()).apply {
        add(JBScrollPane(prefsTable), BorderLayout.CENTER)
    }

    private fun protoCard() = JPanel(BorderLayout()).apply {
        // The box takes the line's width whatever its longest type is (D-243 V3).
        add(JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            border = JBUI.Borders.empty(2, 10)
            add(JBLabel("Message type"), BorderLayout.WEST); add(protoType, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(protoContent, BorderLayout.CENTER)
    }

    private fun folderCard() = JPanel(BorderLayout()).apply {
        folderTable.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (e.clickCount == 2) folderModel.listing?.entries?.getOrNull(folderTable.selectedRow)?.let { if (it.dir) openFolder(it.path) else openFile(it.path) }
            }
        })
        add(JBScrollPane(folderTable), BorderLayout.CENTER)
    }

    private fun fileCard() = JPanel(BorderLayout()).apply {
        add(fileContent, BorderLayout.CENTER)
    }

    // ---- the strip's actions, by card ----

    private fun reread() {
        when (card) {
            DataCard.TABLE -> reloadPage()
            DataCard.PREFS -> prefsStore?.let { openPrefs(it) }
            DataCard.PROTO -> protoStore?.let { readProto(it) }
            DataCard.FOLDER -> folderPath?.let { openFolder(it) }
            DataCard.FILE -> filePath?.let { openFile(it) }
            DataCard.EMPTY -> Unit
        }
        // The tree is read again whatever is open: the counts move with the app.
        load()
    }

    private fun add() {
        when (card) {
            DataCard.TABLE -> grid?.editable?.let { g -> exec(gridStore!!, g.insert()) { reloadPage() } } ?: run { status.text = grid?.readOnlyReason ?: "Run a query on a table to edit it" }
            DataCard.PREFS -> addKey()
            DataCard.FOLDER -> newFolder()
            else -> Unit
        }
    }

    private fun remove() {
        when (card) {
            DataCard.TABLE -> deleteRow()
            DataCard.PREFS -> removeKey()
            DataCard.FOLDER -> folderModel.listing?.entries?.getOrNull(folderTable.selectedRow)?.let { delete(it.path) } ?: run { status.text = "Select an entry first." }
            DataCard.FILE -> filePath?.let { delete(it) }
            else -> Unit
        }
    }

    private fun upload() {
        when (card) {
            DataCard.FOLDER -> folderPath?.let { upload(it) }
            DataCard.FILE -> filePath?.let { upload(it, replace = true) }
            else -> Unit
        }
    }

    private fun save() {
        when (card) {
            DataCard.TABLE -> saveCsv()
            DataCard.FILE -> saveFile()
            else -> Unit
        }
    }

    /** The rows the grid shows now as CSV (what Save as CSV writes). */
    fun gridCsv(): String = DataCaptions.csv(
        (0 until gridModel.columnCount).map { gridModel.getColumnName(it) },
        (0 until gridModel.rowCount).map { r -> (0 until gridModel.columnCount).map { c -> gridModel.getValueAt(r, c).toString() } },
    )

    private fun saveCsv() {
        val name = (currentTable() ?: "result") + ".csv"
        val wrapper = FileChooserFactory.getInstance().createSaveFileDialog(FileSaverDescriptor("Save as CSV", "The rows the grid shows"), project)
        val target = wrapper.save(name)?.file ?: return
        target.writeText(gridCsv())
        status.text = "Saved ${Units.count(gridModel.rowCount, "row")} to ${target.path}."
    }

    // ---- loading ----

    /** Reads the app's stores again and rebuilds the tree. */
    fun load(): Unit = request("data.list", StoreList.serializer(), JsonObject(emptyMap())) { list ->
        // An error said by an earlier read is not this read's statement.
        if (card == DataCard.EMPTY) status.text = ""
        root.removeAllChildren()
        for (group in DataBrowser.tree(list)) {
            val g = DefaultMutableTreeNode(group)
            group.children.forEach { c -> g.add(DefaultMutableTreeNode(c).also { n -> if (c.kind == DataNodeKind.DATABASE || c.kind == DataNodeKind.FOLDER) n.add(DefaultMutableTreeNode(LOADING)) }) }
            root.add(g)
        }
        treeModel.reload()
        for (i in 0 until tree.rowCount) tree.expandRow(i).also { if (i > 3) return@also }
        // Nothing chosen yet: the line above says what the tree holds and when it was read (rule 5).
        if (card == DataCard.EMPTY) {
            factsLabel.text = (list.completeness.firstOrNull()?.reason ?: "${if (list.stores.isEmpty()) "no stores" else DataCaptions.stores(list.stores.size)} · read ${now()}")
        }
    }

    private fun expand(n: DefaultMutableTreeNode) {
        val node = n.userObject as? DataNode ?: return
        if (n.childCount != 1 || (n.firstChild as DefaultMutableTreeNode).userObject != LOADING) return
        when (node.kind) {
            DataNodeKind.DATABASE -> request("data.db.schema", DbSchema.serializer(), obj("store" to node.store!!)) { schema ->
                val store = node.store!!
                schemas[store] = schema
                n.removeAllChildren()
                DataBrowser.tables(store, schema.objects).forEach { n.add(DefaultMutableTreeNode(it)) }
                treeModel.nodeStructureChanged(n)
            }
            DataNodeKind.FOLDER -> request("data.files.list", FileListing.serializer(), obj("path" to node.path!!)) { listing ->
                n.removeAllChildren()
                listing.entries.forEach { e ->
                    n.add(DefaultMutableTreeNode(DataNode(if (e.dir) DataNodeKind.FOLDER else DataNodeKind.FILE, e.name, if (e.dir) "" else Units.bytes(e.sizeBytes), path = e.path)).also { if (e.dir) it.add(DefaultMutableTreeNode(LOADING)) })
                }
                treeModel.nodeStructureChanged(n)
            }
            else -> Unit
        }
    }

    private val schemas = HashMap<String, DbSchema>()

    private fun open(n: DefaultMutableTreeNode) {
        val node = n.userObject as? DataNode ?: return
        when (node.kind) {
            DataNodeKind.TABLE -> openTable(node.store!!, node.table!!)
            DataNodeKind.DATABASE -> { expand(n); showDatabase(node.store!!) }
            DataNodeKind.PREFS -> openPrefs(node.store!!)
            DataNodeKind.PROTO -> { protoStore = node.store; loadProtoTypes(); readProto(node.store!!) }
            DataNodeKind.FOLDER -> openFolder(node.path!!)
            DataNodeKind.FILE -> openFile(node.path!!)
            DataNodeKind.GROUP -> if (card != DataCard.EMPTY) showCard(DataCard.EMPTY, EMPTY, "", "")
        }
    }

    /** A store's name as the tree shows it (the id without its kind prefix is not always the name). */
    private fun storeName(store: String): String {
        val root = root
        return root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.firstNotNullOfOrNull { n -> (n.userObject as? DataNode)?.takeIf { it.store == store && it.table == null }?.label } ?: store.substringAfter(':')
    }

    private fun showDatabase(store: String) {
        gridStore = store
        grid = null
        queryPage = null
        consoleQuery = null
        sql.text = ""
        gridModel.fireTableStructureChanged()
        pageLabel.text = ""
        pageTotal = null
        status.text = "Choose a table, or run SQL on ${storeName(store)}."
        showCard(DataCard.TABLE, TABLE, storeName(store), "")
    }

    fun openTable(store: String, name: String) {
        val table = schemas[store]?.objects?.firstOrNull { it.name == name } ?: return
        gridStore = store
        grid = RowGrid(table)
        gridTable = name
        consoleQuery = null
        offset = 0
        sql.text = "SELECT * FROM ${SqlStatements.identifier(name)}"
        showCard(DataCard.TABLE, TABLE, "${storeName(store)} › $name", "")
        reloadPage()
        status.text = TABLE_HINT(grid)
        failed = false
        // How DTA reaches the store is the line's tooltip: the line itself stays short at a narrow width.
        status.label.toolTipText = schemas[store]?.accessNote?.let { it.replaceFirstChar(Char::uppercase) + "." }
    }

    internal fun nextPage() { offset += PAGE; reloadPage() }

    private fun reloadPage() {
        val store = gridStore ?: return
        val select = consoleQuery ?: grid?.select ?: return
        request("data.db.query", QueryPage.serializer(), obj("store" to store, "sql" to select, "offset" to offset, "limit" to PAGE)) { page ->
            if (consoleQuery == null) grid?.show(page) else queryPage = page
            gridModel.fireTableStructureChanged()
            // D-328: what shows now is said, not the failure of the query before it.
            if (consoleQuery != null) { status.text = QUERY_HINT; failed = false }
            else if (failed) { status.text = TABLE_HINT(grid); failed = false }
            gridWidths.apply("$store|${if (consoleQuery == null) gridTable else "sql"}")
            pageLabel.text = if (page.rows.isEmpty()) "No rows" else "Rows ${page.offset + 1}–${page.offset + page.rows.size}" + (page.total?.let { " of $it" } ?: "")
            pageTotal = page.total
            factsLabel.text = DataCaptions.facts(gridModel.columnCount, page.rows.size, page.total?.toLong(), now())
            strip.updateActionsAsync()
        }
    }

    /** Tests: runs [text] as if typed in the console. */
    internal fun runSql(text: String) { sql.text = text; sql.caretPosition = sql.document.length; runConsole() }

    /** Tests: where the SQL box's caret is (a long line scrolls the box to it). */
    internal val sqlCaret: Int get() = sql.caretPosition

    private fun runConsole() {
        val store = gridStore ?: return
        val text = sql.text.trim().takeIf { it.isNotEmpty() } ?: return
        // The box shows its start again: a long line left it scrolled with the first letter cut off (D-328).
        sql.caretPosition = 0
        if (SqlStatements.kind(text) == SqlKind.QUERY) {
            // The table's own page stays editable; any other query is a read-only result.
            val own = grid?.let { text.equals("SELECT * FROM ${SqlStatements.identifier(it.columns.let { _ -> currentTable() ?: "" })}", ignoreCase = true) } == true
            consoleQuery = if (own) null else text
            if (!own) queryPage = null
            offset = 0
            reloadPage()
        } else {
            exec(store, text) { reloadPage(); load() }
        }
    }

    private fun currentTable(): String? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.let { (it.userObject as? DataNode)?.table }

    private fun deleteRow() {
        val g = grid?.editable ?: return run { status.text = grid?.readOnlyReason ?: "Choose a table" }
        val row = table.selectedRow.takeIf { it >= 0 } ?: return run { status.text = "Select a row first." }
        if (Messages.showYesNoDialog(project, "Delete this row from ${currentTable()}?", "Delete Row", null) != Messages.YES) return
        exec(gridStore!!, g.delete(row)) { reloadPage() }
    }

    private fun exec(store: String, statement: String, then: () -> Unit) {
        status.text = "Running…"
        scope.launch {
            val result = runCatching { call("data.db.exec", obj("store" to store, "sql" to statement)) }
            ui.invoke(Runnable {
                result.fold({ r ->
                    val w = r["write"] as? JsonObject
                    status.text = ((w?.get("change") as? JsonPrimitive)?.content ?: "Done") +
                        (((r["exec"] as? JsonObject)?.get("invalidated") as? JsonPrimitive)?.content?.toIntOrNull()?.takeIf { it > 0 }?.let { " · Room told, the app's screens follow" } ?: "")
                    then()
                }, { failed = true; status.text = it.message ?: it.javaClass.simpleName })
            })
        }
    }

    // ---- preferences ----

    fun openPrefs(store: String): Unit = request("data.prefs.read", PrefsContent.serializer(), obj("store" to store)) { content ->
        prefsStore = store
        prefs = PrefsGrid(content.entries)
        prefsModel.fireTableDataChanged()
        prefsWidths.apply("prefs|$store")
        showCard(DataCard.PREFS, PREFS, storeName(store), DataCaptions.keys(content.entries.size, now()))
        pageLabel.text = ""
        status.text = "Double-click a value to edit it. ${content.accessNote.replaceFirstChar(Char::uppercase)}."
    }

    private fun setPref(store: String, key: String, value: String, type: PrefType): Unit = write("data.prefs.set", obj("store" to store, "key" to key, "value" to value, "type" to type.wireName)) { openPrefs(store) }

    private fun addKey() {
        val store = prefsStore ?: return
        val key = Messages.showInputDialog(project, "Key:", "Add Key", null)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val types = PrefType.entries.map { it.wireName }.toTypedArray()
        val type = Messages.showEditableChooseDialog("Type of $key:", "Add Key", null, types, "string", null) ?: return
        val value = Messages.showInputDialog(project, "Value ($type):", "Add Key", null) ?: return
        runCatching { PrefType.ofWire(type).parseFor(key, value) }.onFailure { status.text = it.message; return }
        setPref(store, key, value, PrefType.ofWire(type))
    }

    private fun removeKey() {
        val store = prefsStore ?: return
        val key = prefs?.entries?.getOrNull(prefsTable.selectedRow)?.key ?: return run { status.text = "Select a key first." }
        if (Messages.showYesNoDialog(project, "Remove $key from $store?", "Remove Key", null) != Messages.YES) return
        write("data.prefs.remove", JsonObject(mapOf("store" to JsonPrimitive(store), "keys" to JsonArray(listOf(JsonPrimitive(key)))))) { openPrefs(store) }
    }

    // ---- Proto DataStore ----

    private fun readProto(store: String) {
        val type = (protoType.editor.item as? String)?.trim()?.takeIf { it.isNotEmpty() }
        request("data.proto.read", ProtoContent.serializer(), JsonObject(obj("store" to store) + (type?.let { mapOf("type" to JsonPrimitive(it)) } ?: emptyMap()))) { content ->
            protoJson = content.decoded?.toString()
            content.type?.let { protoType.editor.item = it }
            protoContent.removeAll()
            val node = protoJson?.let { DataTrees.json(it) }
            protoContent.add(if (node != null) BodyTree(node) { } else JBLabel("Nothing decoded.").apply { border = JBUI.Borders.empty(12) }, BorderLayout.CENTER)
            protoContent.revalidate()
            showCard(DataCard.PROTO, PROTO, storeName(store), "${Units.bytes(content.sizeBytes.toLong())} · read ${now()}")
            pageLabel.text = ""
            status.text = listOf(content.decodeNote ?: "not decoded", content.accessNote).joinToString(" ") { it.replaceFirstChar(Char::uppercase).removeSuffix(".") + "." }
        }
    }

    /** The message types of the app's schema sets (Schemas tab), offered in the Type box; [call] wraps the list as {"items": […]}. */
    private fun loadProtoTypes() {
        scope.launch {
            val types = runCatching {
                (call("network.schema.list", JsonObject(emptyMap()))["items"] as? JsonArray ?: JsonArray(emptyList())).flatMap { set ->
                    ((set as? JsonObject)?.get("types") as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }
                }
            }.getOrDefault(emptyList())
            ui.invoke(Runnable {
                val current = protoType.editor.item
                protoType.removeAllItems()
                types.sorted().forEach(protoType::addItem)
                protoType.editor.item = current
            })
        }
    }

    private fun editProto() {
        val store = protoStore ?: return
        val type = (protoType.editor.item as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return run { status.text = "Give the message type first (from the Schemas tab)." }
        val area = JBTextArea(protoJson ?: "{}", 16, 60)
        val ok = com.intellij.openapi.ui.DialogBuilder(project).apply {
            setTitle("Replace $store with a $type")
            setCenterPanel(JBScrollPane(area))
        }.showAndGet()
        if (!ok) return
        write("data.proto.write", obj("store" to store, "type" to type, "json" to area.text)) { readProto(store) }
    }

    // ---- files ----

    fun openFolder(path: String): Unit = request("data.files.list", FileListing.serializer(), obj("path" to path)) { listing ->
        folderPath = listing.path
        folderModel.listing = listing
        folderModel.fireTableDataChanged()
        folderWidths.apply("folder|${listing.path}")
        showCard(DataCard.FOLDER, FOLDER, listing.path, DataCaptions.entries(listing.total.toInt(), now()))
        pageLabel.text = ""
        status.text = "Double-click an entry to open it."
    }

    fun openFile(path: String): Unit = request("data.files.read", FileContent.serializer(), obj("path" to path)) { content ->
        filePath = path
        fileContent.removeAll()
        val text = content.text
        if (text != null) {
            editor.show(text, path.substringAfterLast('.', "txt").takeIf { it.length in 1..5 } ?: "txt")
            fileContent.add(editor, BorderLayout.CENTER)
        } else {
            fileContent.add(JBLabel("Binary file: use Save to… to open it on this computer.").apply { border = JBUI.Borders.empty(12) }, BorderLayout.NORTH)
        }
        fileContent.revalidate()
        showCard(DataCard.FILE, FILE, path, "${Units.bytes(content.sizeBytes)} · read ${now()}")
        pageLabel.text = ""
        status.text = ""
    }

    private fun saveFile() {
        val path = filePath ?: return
        val wrapper = FileChooserFactory.getInstance().createSaveFileDialog(FileSaverDescriptor("Save File", "Where to save $path"), project)
        val target = wrapper.save(path.substringAfterLast('/'))?.file ?: return
        write("data.files.read", obj("path" to path, "output" to target.path)) { status.text = "Saved to ${target.path}." }
    }

    private fun upload(path: String, replace: Boolean = false) {
        val chosen = FileChooser.chooseFile(FileChooserDescriptorFactory.createSingleFileDescriptor(), project, null) ?: return
        val target = if (replace) path else path.trimEnd('/') + "/" + chosen.name
        write("data.files.write", obj("path" to target, "input" to chosen.path)) { if (replace) openFile(target) else openFolder(path) }
    }

    private fun newFolder() {
        val base = folderPath ?: return
        val name = Messages.showInputDialog(project, "Folder name:", "New Folder", null)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        write("data.files.mkdir", obj("path" to base.trimEnd('/') + "/" + name)) { openFolder(base) }
    }

    private fun delete(path: String) {
        if (Messages.showYesNoDialog(project, "Delete $path (with everything in it)?", "Delete", null) != Messages.YES) return
        write("data.files.delete", obj("path" to path)) { openFolder(path.substringBeforeLast('/').let { if (it.endsWith(":")) "$it/" else it }) }
    }

    // ---- plumbing ----

    private fun write(op: String, params: JsonObject, then: () -> Unit) {
        status.text = "Working…"
        scope.launch {
            val result = runCatching { call(op, params) }
            ui.invoke(Runnable {
                result.fold({ r ->
                    status.text = (r["change"] as? JsonPrimitive)?.content?.let { c -> "${(r["store"] as? JsonPrimitive)?.content}: $c" + if ((r["access"] as? JsonPrimitive)?.content == "file") " (written to the file; the app reads it on next open)" else "" } ?: "Done."
                    then()
                }, { failed = true; status.text = it.message ?: it.javaClass.simpleName })
            })
        }
    }

    /** True while the statement line holds a failure: a later success says what it shows now, not the old failure. */
    private var failed = false

    private fun <T> request(op: String, s: KSerializer<T>, params: JsonObject, show: (T) -> Unit) {
        scope.launch {
            val result = runCatching { DtaJson.decodeFromJsonElement(s, call(op, params)) }
            ui.invoke(Runnable { result.fold(show) { failed = true; status.text = it.message ?: it.javaClass.simpleName } })
        }
    }

    private fun obj(vararg pairs: Pair<String, Any>): JsonObject = JsonObject(pairs.associate { (k, v) -> k to (if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString())) as JsonElement })

    companion object {
        const val PAGE = 100
        private const val EMPTY = "empty"
        private const val TABLE = "table"
        private const val PREFS = "prefs"
        private const val PROTO = "proto"
        private const val FOLDER = "folder"
        private const val FILE = "file"
        private const val QUERY_HINT = "A query's result is read-only. Open a table to edit its rows."
        private val TABLE_HINT: (RowGrid?) -> String = { g -> g?.readOnlyReason?.replaceFirstChar(Char::uppercase)?.plus(".") ?: "Double-click a cell to change it (an UPDATE in the app's database)." }
        private val LOADING = DataNode(DataNodeKind.GROUP, "Loading…")
    }
}
