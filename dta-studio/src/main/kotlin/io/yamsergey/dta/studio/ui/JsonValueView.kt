package io.yamsergey.dta.studio.ui

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.present.network.DataTrees
import io.yamsergey.dta.studio.network.BodyEditor
import io.yamsergey.dta.studio.network.BodyTree
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import javax.swing.JPanel

/**
 * One JSON value, readable (feature 031): the Network body viewer's parts — the IDE's JSON editor
 * (highlighting, folding, find), the body tree and graph — under a one-line header, with Copy,
 * Expand/Collapse and, for an editable value, Edit in place with Apply / Cancel.
 */
class JsonValueView(project: Project) : JPanel(BorderLayout()) {
    enum class Mode(val label: String) { FORMATTED("Formatted"), TREE("Tree"), GRAPH("Graph") }

    private val title = FitLabel().apply { setCopyable(true); show(" ") }
    private val modes = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0))
    private val actions = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0))
    private val content = JPanel(BorderLayout())
    private val editor = BodyEditor(project)
    private val error = JBLabel().apply { foreground = JBColor.RED }
    /** D-270: at the right of the Copy / Expand all / Collapse all row, how much of a cut list is shown and how to read on. */
    private val aside = JPanel(BorderLayout(JBUI.scale(4), 0)).apply { border = JBUI.Borders.empty(2, 0, 2, 12) }
    private var paged: io.yamsergey.dta.present.data.PagedValue? = null
    private var onRead: (Int) -> Unit = {}

    private var text = ""
    private var structured = false
    private var apply: ((String) -> Unit)? = null
    private var mode = Mode.FORMATTED
    private var editing = false
    private var tree: BodyTree? = null
    private var graph: io.yamsergey.dta.studio.network.BodyGraph? = null
    /** The node chosen in Tree or Graph: the other one shows it too (as in Network). */
    private var selectedPath: String? = null

    init {
        add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(4, 8, 4, 12))
            add(title, BorderLayout.CENTER)
            add(modes, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(actions.apply { border = JBUI.Borders.empty(2, 0) }, BorderLayout.WEST)
                // D-292: the aside takes what the actions leave; its reason shrinks (ellipsis, whole text as tooltip), its action stays.
                add(aside, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(content, BorderLayout.CENTER)
        }, BorderLayout.CENTER)
    }

    /**
     * Shows [pretty] (indented JSON) titled [header]; [structured] adds the Tree mode;
     * [onApply], when given, makes it editable: it hears the edited text after Apply.
     */
    fun show(
        header: String, pretty: String, structured: Boolean, onApply: ((String) -> Unit)? = null,
        /** D-270: a list or map the app cut at 200 items; [onRead] hears the index (in its cuts) of the one to read on. */
        paged: io.yamsergey.dta.present.data.PagedValue? = null, onRead: (Int) -> Unit = {},
    ) {
        this.paged = paged
        this.onRead = onRead
        title.show(header)
        text = pretty
        this.structured = structured
        apply = onApply
        editing = false
        tree = null
        graph = null
        selectedPath = null
        if (!structured) mode = Mode.FORMATTED
        rebuild()
    }

    /**
     * D-270: the same value with a page read on (or a read begun or failed): the text and header follow, the tree keeps
     * its open nodes and selection.
     */
    fun refresh(header: String, pretty: String) {
        title.show(header)
        if (pretty == text) {
            tree?.refreshMore()
            renderAside()
            return
        }
        text = pretty
        val open = tree?.expandedPaths()
        val scrolled = tree?.scrollY()
        tree = null
        graph = null
        render()
        open?.let { tree?.expandPaths(it) }
        // The rebuilt tree is laid out later: the position is set now and again once it has its size.
        scrolled?.let { y -> tree?.scrollTo(y); javax.swing.SwingUtilities.invokeLater { tree?.scrollTo(y) } }
    }

    /** What the Formatted aside says ("200 of 500 · Show next 200"); empty when nothing is cut. */
    internal val asideLine: String get() = asideTexts().let { (a, b) -> if (a == null) "" else listOfNotNull(a, b).joinToString(" · ") }

    internal val treeScrollY: Int get() = tree?.scrollY() ?: 0
    internal fun scrollTreeTo(y: Int) { tree?.scrollTo(y) }

    internal val headerMinWidth: Int get() = title.minimumSize.width
    internal val headerTooltip: String? get() = title.toolTipText
    internal fun asideRects(): List<java.awt.Rectangle> = aside.components.filter { it.isVisible }.map { javax.swing.SwingUtilities.convertRectangle(aside, it.bounds, this) }
    internal fun moreRowRight(): Int = tree?.moreRowRight() ?: 0
    /** How many px of the aside's label are cut (0: it reads whole). */
    internal fun asideClippedPx(): Int = -1
    internal fun remeasureTree() { tree?.remeasure() }
    internal val treeViewWidth: Int get() = tree?.viewWidth() ?: 0

    /** The text the viewer shows (Formatted). */
    internal val shownText: String get() = text

    /** What the tree's "more" rows read, in order. */
    internal val moreRows: List<String> get() = if (mode == Mode.TREE) tree?.moreRows.orEmpty() else emptyList()

    /** Presses the [i]th "more" row of the tree, or the Formatted aside's action, as a click does. */
    internal fun pressMore(i: Int) {
        if (mode == Mode.TREE) tree?.pressMore(i) else paged?.cuts?.firstOrNull()?.takeIf { !it.loading }?.let { onRead(0) }
    }

    private fun asideTexts(): Pair<String?, String?> {
        val c = paged?.cuts?.firstOrNull()
        if (c == null || mode != Mode.FORMATTED || editing) return null to null
        return when {
            c.loading -> c.loadingText to null
            c.error != null -> c.errorText to c.errorAction
            else -> "${c.read} of ${c.total}" to c.actionText
        }
    }

    private fun renderAside() {
        aside.removeAll()
        val (text, action) = asideTexts()
        if (text != null) {
            val label = FitLabel().apply {
                horizontalAlignment = javax.swing.SwingConstants.RIGHT
                foreground = if (paged?.cuts?.firstOrNull()?.error != null) JBColor.RED else JBColor.GRAY
                show(text + if (action != null) " ·" else "")
            }
            aside.add(label, BorderLayout.CENTER)
            action?.let { aside.add(ActionLink(it) { onRead(0) }, BorderLayout.EAST) }
        }
        aside.isVisible = aside.componentCount > 0
        aside.revalidate()
        aside.repaint()
    }

    /** Edit in place (the Formatted editor becomes writable); nothing when the value is read-only. */
    fun beginEdit() {
        if (apply == null) return
        editing = true
        mode = Mode.FORMATTED
        rebuild()
    }

    /** Says why an Apply was refused, keeping the edit open. */
    fun refuse(message: String) {
        error.text = message
        error.isVisible = true
    }

    val isEditing: Boolean get() = editing

    /** Shows [m] (what the switch does); Tree and Graph only for an object or array. */
    fun select(m: Mode) { if (m == Mode.FORMATTED || structured) { mode = m; rebuild() } }

    /** Applies [edited] text (what Apply does with the editor's text). */
    fun submit(edited: String) { apply?.invoke(edited) }

    /** The header line shown. */
    val header: String get() = title.text

    private fun rebuild() {
        modes.removeAll()
        // Edit sits in the header for every mode (Graph has its own toolbar below).
        if (apply != null && !editing) modes.add(ActionLink("Edit") { beginEdit() }.apply { border = JBUI.Borders.emptyRight(12) })
        if (structured && !editing) {
            lateinit var switch: com.intellij.ui.dsl.builder.SegmentedButton<Mode>
            modes.add(com.intellij.ui.dsl.builder.panel {
                // Any selection, not only the mouse's: an accessibility action selects too.
                row { switch = segmentedButton(Mode.entries) { text = it.label }.whenItemSelected { if (it != mode) { mode = it; render() } } }
            }.apply { isOpaque = false })
            switch.selectedItem = mode
        }
        render()
        modes.revalidate()
        modes.repaint()
    }

    private fun render() {
        actions.removeAll()
        error.isVisible = false
        if (editing) {
            editor.show(text, "json", editable = true)
            actions.add(ActionLink("Apply") { submit(editor.text()) })
            actions.add(ActionLink("Cancel") { editing = false; rebuild() })
            actions.add(JBLabel("Editing: the value is checked as JSON before it is set.").apply { foreground = JBColor.GRAY })
            actions.add(error)
            setContent(editor)
        } else when (mode) {
            Mode.FORMATTED -> {
                editor.show(text, "json")
                actions.add(ActionLink("Copy") { CopyPasteManager.getInstance().setContents(StringSelection(text)) })
                if (structured) {
                    actions.add(ActionLink("Expand all") { editor.foldAll(false) })
                    actions.add(ActionLink("Collapse all") { editor.foldAll(true) })
                }
                setContent(editor)
            }
            Mode.TREE -> {
                val t = tree ?: DataTrees.json(text)?.let { root -> BodyTree(root, paged, onRead) { selectedPath = it } }?.also { tree = it }
                if (t == null) { mode = Mode.FORMATTED; return render() }
                selectedPath?.let(t::select)
                actions.add(ActionLink("Expand all") { t.expandAll(true) })
                actions.add(ActionLink("Collapse all") { t.expandAll(false) })
                actions.add(JBLabel("Right-click to copy a value or its path").apply { foreground = JBColor.GRAY })
                setContent(t)
            }
            Mode.GRAPH -> {
                val g = graph ?: DataTrees.json(text)?.let { root -> io.yamsergey.dta.studio.network.BodyGraph(root) { selectedPath = it } }?.also { graph = it }
                if (g == null) { mode = Mode.FORMATTED; return render() }
                selectedPath?.let(g::select)
                setContent(g)
            }
        }
        renderAside()
        actions.isVisible = actions.componentCount > 0
        actions.revalidate()
        actions.repaint()
    }

    private fun setContent(c: java.awt.Component) {
        if (content.componentCount != 1 || content.getComponent(0) !== c) {
            content.removeAll()
            content.add(c, BorderLayout.CENTER)
        }
        content.revalidate()
        content.repaint()
    }
}
