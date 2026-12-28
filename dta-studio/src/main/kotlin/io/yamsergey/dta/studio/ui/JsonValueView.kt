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

    private val title = WrappingText(" ", JBColor.foreground())
    private val modes = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0))
    private val actions = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0))
    private val content = JPanel(BorderLayout())
    private val editor = BodyEditor(project)
    private val error = JBLabel().apply { foreground = JBColor.RED }
    /** The Tree's hint: only when it fits whole beside the actions (a narrow viewer drops it, D-293). */
    private val treeHint = JBLabel("Right-click to copy a value or its path").apply { foreground = JBColor.GRAY }

    override fun doLayout() {
        if (treeHint.parent === actions) {
            val gap = (actions.layout as? FlowLayout)?.hgap ?: 0
            val others = actions.components.filter { it !== treeHint && it.isVisible }
            val need = others.sumOf { it.preferredSize.width + gap } + treeHint.preferredSize.width + gap + JBUI.scale(16)
            val fits = need <= width
            if (treeHint.isVisible != fits) { treeHint.isVisible = fits; actions.revalidate() }
        }
        super.doLayout()
    }

    /** D-270: at the right of the Copy / Expand all / Collapse all row, how much of a cut list is shown and how to read on. */
    private val aside = JPanel(BorderLayout(JBUI.scale(4), 0)).apply { border = JBUI.Borders.empty(2, 0, 2, 4) }
    /** The actions row with the aside at its right; the aside goes to a line of its own when both do not fit (D-292). */
    private val asideRow = JPanel()
    private var paged: io.yamsergey.dta.present.data.PagedValue? = null
    private var totals: List<Pair<List<String>, Int>>? = null
    private var functions: List<List<String>> = emptyList()
    private var onRead: (Int) -> Unit = {}

    private var text = ""
    private var structured = false
    private var apply: ((String) -> Unit)? = null
    private var mode = Mode.FORMATTED
    private var editing = false
    private var tree: BodyTree? = null
    private var graph: io.yamsergey.dta.studio.network.BodyGraph? = null
    /** The graph's open cards and view, kept while it is built again for a page read on. */
    private var graphKept: io.yamsergey.dta.studio.network.BodyGraph.State? = null
    /** What the graph of each value shown under a key looked like when another value took its place. */
    private val graphStates = HashMap<String, io.yamsergey.dta.studio.network.BodyGraph.State>()
    private var shownKey: String? = null
    /** The node chosen in Tree or Graph: the other one shows it too (as in Network). */
    private var selectedPath: String? = null

    init {
        add(JPanel().apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(4, 8, 4, 12))
            // D-293: the header beside the switch when it fits in one line, else wrapped on a line of its own above it: never cut.
            layout = HeaderLayout(title, modes)
            add(title)
            add(modes)
        }, BorderLayout.NORTH)
        add(JPanel(BorderLayout()).apply {
            add(asideRow.apply {
                layout = AsideRowLayout(actions.apply { border = JBUI.Borders.empty(2, 0) }, aside)
                add(actions)
                add(aside)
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
        /** D-300: the app's true size of each cut list (by its place in the value), shown as its count; default: the paged value's. */
        totals: List<Pair<List<String>, Int>>? = null,
        /** The places of the value that hold a function: Tree and Graph draw them as one, any other text as the string it is. */
        functions: List<List<String>> = emptyList(),
        /** Names the value across reads (a ViewModel's property): its graph keeps open cards, zoom and position. */
        key: String? = null,
    ) {
        shownKey?.let { was -> (graph?.state() ?: graphKept)?.let { graphStates[was] = it } }
        shownKey = key
        this.functions = functions
        this.totals = totals
        this.paged = paged
        this.onRead = onRead
        title.text = header
        text = pretty
        this.structured = structured
        apply = onApply
        editing = false
        tree = null
        graph = null
        graphKept = key?.let(graphStates::get)
        selectedPath = null
        if (!structured) mode = Mode.FORMATTED
        rebuild()
    }

    /**
     * D-270: the same value with a page read on (or a read begun or failed): the text and header follow, the tree keeps
     * its open nodes and selection.
     */
    fun refresh(
        header: String, pretty: String,
        /** A value put together from several (all properties) is made anew at each step of a read: its cuts and totals. */
        paged: io.yamsergey.dta.present.data.PagedValue? = this.paged, totals: List<Pair<List<String>, Int>>? = this.totals,
        functions: List<List<String>> = this.functions,
    ) {
        title.text = header
        this.functions = functions
        val same = paged === this.paged
        this.paged = paged
        this.totals = totals
        if (pretty == text && same) {
            tree?.refreshMore()
            graph?.refreshCuts()
            renderAside()
            return
        }
        text = pretty
        val open = tree?.expandedPaths()
        val scrolled = tree?.scrollY()
        tree = null
        graph?.let { graphKept = it.state() }
        graph = null
        render()
        open?.let { tree?.expandPaths(it) }
        // The rebuilt tree is laid out later: the position is set now and again once it has its size.
        scrolled?.let { y -> tree?.scrollTo(y); javax.swing.SwingUtilities.invokeLater { tree?.scrollTo(y); tree?.revealPending() } }
    }

    /** What the Formatted aside says ("200 of 500 · Show next 200"); empty when nothing is cut. */
    internal val asideLine: String get() = asideTexts().let { (a, b) -> if (a == null) "" else listOfNotNull(a, b).joinToString(" · ") }

    /** The rows of the Graph's first card, as they read. */
    internal val graphRows: List<String> get() = if (mode == Mode.GRAPH) graph?.rowTexts().orEmpty() else emptyList()
    internal val graphDrawnCutRow: String? get() = graph?.drawnCutRow()
    internal fun graphCardWidthAt(path: String): Int? = graph?.cardWidth(path)
    internal val graphCardWidth: Int? get() = graph?.cardWidth()
    internal val graphCutRowInView: Boolean get() = graph?.cutRowInView() == true
    internal val graphCutRow: String? get() = graph?.heldCutRow()
    internal val graphViewOffset: Pair<Double, Double>? get() = graph?.viewOffset()
    internal val graphView: Triple<Double, Double, Double>? get() = if (mode == Mode.GRAPH) graph?.view() else null
    internal val graphCards: List<String> get() = if (mode == Mode.GRAPH) graph?.cardPaths().orEmpty() else emptyList()
    internal fun zoomGraph(factor: Double) { graph?.zoom(factor) }
    /** Presses the first card's row that reads [text], as a click does. */
    internal fun pressGraphRow(text: String) { graph?.press(text) }
    internal fun expandTree() { tree?.expandAll(true) }
    internal fun showMoreRowAtBottom() { tree?.showMoreRowAtBottom() }
    /** How many px of the tree's last "more" row are out of view. */
    internal fun moreRowClippedPx(): Int = tree?.moreRowClippedPx() ?: 0
    internal val treeScrollY: Int get() = tree?.scrollY() ?: 0
    internal fun scrollTreeTo(y: Int) { tree?.scrollTo(y) }

    /** How many px of the header's text do not show (0: whole). */
    internal fun headerClippedPx(): Int = maxOf(0, title.preferredSize.height - title.height)
    internal val treeHintShown: Boolean get() = treeHint.parent === actions && treeHint.isVisible
    /** How many px of the actions row do not show (0: every action and the hint, when shown, whole). */
    internal fun actionsClippedPx(): Int = actions.components.filter { it.isVisible }.sumOf { maxOf(0, it.preferredSize.width - it.width) }
    /** How many px of the aside's height do not show (0: its line is as tall as its text). */
    internal fun asideVerticalClippedPx(): Int = maxOf(0, asideRow.layout.preferredLayoutSize(asideRow).height - asideRow.height)
    internal val headerFontFamily: String get() = title.font.family
    /** The first rows of the tree as they read (name, then its count). */
    internal fun treeRowTexts(): List<String> = tree?.rowTexts().orEmpty()
    internal val headerMinWidth: Int get() = title.minimumSize.width
    internal fun asideRects(): List<java.awt.Rectangle> = aside.components.filter { it.isVisible }.map { javax.swing.SwingUtilities.convertRectangle(aside, it.bounds, this) }
    internal fun moreRowRight(): Int = tree?.moreRowRight() ?: 0
    /** How many px of the aside's label are cut (0: it reads whole). */
    /** The width the aside needs to read whole (its label and its action, with the gap and the margins). */
    internal fun asideNeededPx(): Int = aside.preferredSize.width
    internal fun actionsPreferredPx(): Int = actions.preferredSize.width
    internal fun asideLinkClippedPx(): Int = aside.components.firstOrNull { it is com.intellij.ui.components.ActionLink }?.let { maxOf(0, it.preferredSize.width - it.width) } ?: 0
    internal fun asideLabelTooltip(): String? = (aside.components.firstOrNull { it is FitLabel } as? FitLabel)?.toolTipText
    /** Stands in for a wider font (the CI's Linux fonts): the aside's texts at [factor] times their size. */
    internal fun scaleAsideFont(factor: Float) { aside.components.forEach { it.font = it.font.deriveFont(it.font.size2D * factor) }; asideRow.revalidate() }
    internal fun asideClippedPx(): Int = (aside.components.firstOrNull { it is FitLabel }?.let { maxOf(0, it.preferredSize.width - it.width) } ?: 0)
    internal fun remeasureTree() { tree?.remeasure() }
    internal val treeViewWidth: Int get() = tree?.viewWidth() ?: 0

    /** The text the viewer shows (Formatted). */
    internal val shownText: String get() = display().first

    /** Formatted as it reads, and where its functions stand: a function unquoted (D-378). Edit and Copy keep [text], which is JSON. */
    private fun display(): Pair<String, List<IntRange>> {
        val asItIs = text to emptyList<IntRange>()
        if (functions.isEmpty()) return asItIs
        val value = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) }.getOrNull() ?: return asItIs
        val marked = io.yamsergey.dta.present.data.FunctionPlaces.marked(value, functions).toString()
        val printed = io.yamsergey.dta.present.network.PrettyJson.format(marked) ?: marked
        return io.yamsergey.dta.present.data.FunctionPlaces.unquoted(printed) to io.yamsergey.dta.present.data.FunctionPlaces.spans(printed)
    }

    /** What the tree's "more" rows read, in order. */
    internal val moreRows: List<String> get() = if (mode == Mode.TREE) tree?.moreRows.orEmpty() else emptyList()

    /** Presses the [i]th "more" row of the tree, or the Formatted aside's action, as a click does. */
    internal fun pressMore(i: Int) {
        if (mode == Mode.TREE) tree?.pressMore(i) else paged?.cuts?.firstOrNull()?.takeIf { !it.loading }?.let { onRead(0) }
    }

    private fun asideTexts(): Pair<String?, String?> {
        val p = paged
        val c = p?.cuts?.firstOrNull()
        if (c == null || mode != Mode.FORMATTED || editing) return null to null
        return when {
            c.loading -> listOfNotNull(p.asideName(c), c.loadingText).joinToString(": ") to null
            c.error != null -> c.errorText to c.errorAction
            else -> p.asideText() to c.actionText
        }
    }

    private fun renderAside() {
        aside.removeAll()
        val (text, action) = asideTexts()
        if (text != null) {
            val label = FitLabel().apply {
                horizontalAlignment = javax.swing.SwingConstants.RIGHT
                foreground = if (paged?.cuts?.firstOrNull()?.error != null) JBColor.RED else JBColor.GRAY
                show(text)
            }
            aside.add(label, BorderLayout.CENTER)
            action?.let { aside.add(ActionLink(it) { onRead(0) }, BorderLayout.EAST) }
        }
        aside.isVisible = aside.componentCount > 0
        asideRow.revalidate()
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
                val (shown, plain) = display()
                editor.show(shown, "json", plain = plain)
                actions.add(ActionLink("Copy") { CopyPasteManager.getInstance().setContents(StringSelection(text)) })
                if (structured) {
                    actions.add(ActionLink("Expand all") { editor.foldAll(false) })
                    actions.add(ActionLink("Collapse all") { editor.foldAll(true) })
                }
                setContent(editor)
            }
            Mode.TREE -> {
                val t = tree ?: DataTrees.json(text, functions)?.let { root -> BodyTree(root, paged, onRead, totals ?: paged?.totals().orEmpty()) { selectedPath = it } }?.also { tree = it }
                if (t == null) { mode = Mode.FORMATTED; return render() }
                selectedPath?.let(t::select)
                actions.add(ActionLink("Expand all") { t.expandAll(true) })
                actions.add(ActionLink("Collapse all") { t.expandAll(false) })
                actions.add(treeHint)
                setContent(t)
            }
            Mode.GRAPH -> {
                val g = graph ?: DataTrees.json(text, functions)?.let { root -> io.yamsergey.dta.studio.network.BodyGraph(root, paged, onRead, totals ?: paged?.totals().orEmpty()) { selectedPath = it } }
                    ?.also { g -> graph = g; graphKept?.let(g::restore); graphKept = null }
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

/**
 * D-292: [actions] at the left and [aside] at the right of one row; when the aside's whole text and the actions do not fit
 * side by side, the aside takes its own row below (right aligned), so a reason is not cut at a narrow width.
 */
private class AsideRowLayout(private val actions: java.awt.Component, private val aside: java.awt.Component) : java.awt.LayoutManager {
    override fun addLayoutComponent(name: String?, comp: java.awt.Component?) {}
    override fun removeLayoutComponent(comp: java.awt.Component?) {}

    private fun room(parent: java.awt.Container) = parent.width - parent.insets.left - parent.insets.right

    private fun stacked(parent: java.awt.Container): Boolean {
        val w = room(parent)
        return aside.isVisible && w > 0 && actions.preferredSize.width + aside.preferredSize.width > w
    }

    override fun preferredLayoutSize(parent: java.awt.Container): java.awt.Dimension {
        val a = actions.preferredSize
        val n = if (aside.isVisible) aside.preferredSize else java.awt.Dimension()
        return if (stacked(parent)) java.awt.Dimension(maxOf(a.width, 0), a.height + n.height) else java.awt.Dimension(a.width + n.width, maxOf(a.height, n.height))
    }

    override fun minimumLayoutSize(parent: java.awt.Container) = java.awt.Dimension(0, preferredLayoutSize(parent).height)

    override fun layoutContainer(parent: java.awt.Container) {
        val w = room(parent)
        val x = parent.insets.left
        val a = actions.preferredSize
        val n = aside.preferredSize
        if (!aside.isVisible) { actions.setBounds(x, 0, minOf(a.width, w), a.height); return }
        if (a.width + n.width <= w) {
            val h = maxOf(a.height, n.height)
            actions.setBounds(x, 0, a.width, h)
            aside.setBounds(x + w - n.width, 0, n.width, h)
        } else {
            actions.setBounds(x, 0, minOf(a.width, w), a.height)
            aside.setBounds(x, a.height, w, n.height)
            // The row was sized before its width was known (one line): size it again for two.
            if (parent.height < a.height + n.height + parent.insets.top + parent.insets.bottom) javax.swing.SwingUtilities.invokeLater { parent.revalidate() }
        }
    }
}

/**
 * D-293: [title] at the left of [modes] when its text fits one line beside them; else [title] wrapped over the full width and
 * [modes] on a line below it, right aligned. The header is never cut mid-phrase, and it asks no width of its own.
 */
private class HeaderLayout(private val title: javax.swing.JComponent, private val modes: java.awt.Component) : java.awt.LayoutManager {
    override fun addLayoutComponent(name: String?, comp: java.awt.Component?) {}
    override fun removeLayoutComponent(comp: java.awt.Component?) {}

    private fun room(parent: java.awt.Container) = parent.width - parent.insets.left - parent.insets.right

    private fun oneLine(parent: java.awt.Container): Boolean {
        val w = room(parent)
        if (w <= 0) return true
        val text = (title as? javax.swing.text.JTextComponent)?.text.orEmpty()
        val needed = title.getFontMetrics(title.font).stringWidth(text) + JBUI.scale(8)
        return needed + modes.preferredSize.width <= w
    }

    private fun titleHeight(width: Int): Int {
        title.setSize(maxOf(width, 1), Short.MAX_VALUE.toInt())
        return title.preferredSize.height
    }

    override fun preferredLayoutSize(parent: java.awt.Container): java.awt.Dimension {
        val w = room(parent)
        val m = modes.preferredSize
        return if (oneLine(parent)) java.awt.Dimension(JBUI.scale(40) + m.width, maxOf(m.height, titleHeight(w - m.width)))
        else java.awt.Dimension(JBUI.scale(40), titleHeight(w) + m.height)
    }

    // The mode switch is never cut: the header asks for its width (a split too narrow for it stacks).
    override fun minimumLayoutSize(parent: java.awt.Container) =
        java.awt.Dimension(maxOf(JBUI.scale(40), modes.preferredSize.width + parent.insets.left + parent.insets.right), preferredLayoutSize(parent).height)

    override fun layoutContainer(parent: java.awt.Container) {
        val x = parent.insets.left
        val w = room(parent)
        val m = modes.preferredSize
        if (oneLine(parent)) {
            val h = maxOf(m.height, titleHeight(w - m.width))
            title.setBounds(x, (h - title.preferredSize.height) / 2, w - m.width, title.preferredSize.height)
            modes.setBounds(x + w - m.width, (h - m.height) / 2, m.width, m.height)
        } else {
            val th = titleHeight(w)
            title.setBounds(x, 0, w, th)
            modes.setBounds(x + maxOf(0, w - m.width), th, minOf(m.width, w), m.height)
        }
    }
}
