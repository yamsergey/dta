package io.yamsergey.dta.studio.network

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeUIHelper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import io.yamsergey.dta.present.network.DataNode
import io.yamsergey.dta.present.network.NodeKind
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.KeyStroke
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * The body as an expandable tree (feature 022, US2): key, value coloured as the editor colours
 * it, counts on objects, arrays and elements; copy a value or its path; type to search.
 * [onSelect] hears the selected node's path (the graph follows it).
 */
class BodyTree(
    root: DataNode,
    /** D-270: the lists the app cut; each ends with a row that reads the next page ([onMore] hears its index in [PagedValue.cuts]). */
    private val paged: io.yamsergey.dta.present.data.PagedValue? = null,
    private val onMore: (Int) -> Unit = {},
    /** D-300: the app's true size of lists and maps the app cut (a place in the value, a count): the node's count says it. */
    private val totals: List<Pair<List<String>, Int>> = emptyList(),
    private val onSelect: (String) -> Unit,
) : JPanel(BorderLayout()) {
    /** The row after the last item read of a cut list: "300 more · Show next 200", "Reading items 200–399…", or the reason and "Try again". */
    class MoreRow(val segments: List<String>)

    private val nodes = HashMap<String, DefaultMutableTreeNode>()
    private val moreNodes = ArrayList<DefaultMutableTreeNode>()

    /** D-300: the true size of each cut list, by the path of its node. */
    private val totalOf = HashMap<String, Int>()
    private val tree = Tree(DefaultTreeModel(build(root).also { addMoreRows(it) })).apply {
        isRootVisible = true
        showsRootHandles = true
        cellRenderer = Renderer({ row -> paged?.cuts?.firstOrNull { it.segments == row.segments } }, { node -> totalOf[node.path] }) { node -> this.visibleRect.width - indentOf(this, node) }
    }
    private val scroll = JBScrollPane(tree)
    private var quiet = false

    init {
        add(scroll, BorderLayout.CENTER)
        // A panel that gets shorter (a banner above it) must not hide the row of a running or failed read.
        var height = 0
        scroll.viewport.addChangeListener {
            val now = scroll.viewport.extentSize.height
            if (now != height) { height = now; javax.swing.SwingUtilities.invokeLater { revealPending() } }
        }
        // The root and its members open; the rest on demand.
        tree.expandPath(TreePath((tree.model.root as DefaultMutableTreeNode).path))
        TreeUIHelper.getInstance().installTreeSpeedSearch(tree)
        tree.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                val node = (tree.getPathForLocation(e.x, e.y)?.lastPathComponent as? DefaultMutableTreeNode) ?: return
                if (node.userObject is MoreRow) press(node)
            }
        })
        tree.registerKeyboardAction({ (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.takeIf { it.userObject is MoreRow }?.let(::press) }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), JComponent.WHEN_FOCUSED)
        tree.addTreeSelectionListener { if (!quiet) selected()?.let { onSelect(it.path) } }
        val group = DefaultActionGroup(
            action("Copy Value") { it.copyValue },
            action("Copy Path") { it.path },
        )
        PopupHandler.installPopupMenu(tree, group, "DtaBodyTree")
        tree.registerKeyboardAction({ copy { it.copyValue } }, KeyStroke.getKeyStroke(KeyEvent.VK_C, if (com.intellij.openapi.util.SystemInfo.isMac) java.awt.event.InputEvent.META_DOWN_MASK else java.awt.event.InputEvent.CTRL_DOWN_MASK), JComponent.WHEN_FOCUSED)
    }

    /** Selects and reveals the node at [path] without telling [onSelect]. */
    fun select(path: String) {
        val node = nodes[path] ?: return
        quiet = true
        try {
            val tp = TreePath(node.path)
            tree.selectionPath = tp
            tree.scrollPathToVisible(tp)
        } finally {
            quiet = false
        }
    }

    fun expandAll(expand: Boolean) {
        if (expand) TreeUtil.expandAll(tree) else { TreeUtil.collapseAll(tree, 1) }
    }

    private fun cutOf(node: DefaultMutableTreeNode): io.yamsergey.dta.present.data.PagedValue.Cut? =
        (node.userObject as? MoreRow)?.let { row -> paged?.cuts?.firstOrNull { it.segments == row.segments } }

    private fun press(node: DefaultMutableTreeNode) {
        val cut = cutOf(node) ?: return
        if (!cut.loading) onMore(paged!!.cuts.indexOf(cut))
    }

    /** What the rows read, in order ("300 more · Show next 200"); what tests and the robot read. */
    val moreRows: List<String> get() = moreNodes.mapNotNull { n -> cutOf(n)?.let { rowText(it) } }

    /** Presses the [i]th row, as a click on it does. */
    fun pressMore(i: Int) { moreNodes.getOrNull(i)?.let(::press) }

    /** A read started or failed: the rows show it (the items stay as they are). */
    fun refreshMore() {
        moreNodes.forEach { (tree.model as DefaultTreeModel).nodeChanged(it) }
        javax.swing.SwingUtilities.invokeLater { revealPending() }
    }

    /** Scrolls, down or up only, to the row of the read that runs or failed; a row inside a closed node stays closed. */
    fun revealPending() {
        val node = moreNodes.firstOrNull { cutOf(it)?.loading == true } ?: moreNodes.firstOrNull { cutOf(it)?.error != null } ?: return
        reveal(node)
    }

    private fun reveal(node: DefaultMutableTreeNode) {
        val row = tree.getPathBounds(TreePath(node.path)) ?: return
        val seen = tree.visibleRect
        if (seen.height > 0) tree.scrollRectToVisible(java.awt.Rectangle(seen.x, row.y, 1, row.height))
    }

    fun showMoreRowAtBottom() { moreNodes.lastOrNull()?.let(::reveal) }

    fun moreRowClippedPx(): Int {
        val row = moreNodes.lastOrNull()?.let { tree.getPathBounds(TreePath(it.path)) } ?: return 0
        val seen = tree.visibleRect
        return maxOf(0, seen.y - row.y) + maxOf(0, row.y + row.height - (seen.y + seen.height))
    }

    /** The nodes opened, by path: a rebuilt tree (a page was merged) opens the same ones. */
    fun expandedPaths(): Set<String> {
        val rootPath = TreePath((tree.model.root as DefaultMutableTreeNode).path)
        val open = tree.getExpandedDescendants(rootPath)?.toList().orEmpty()
        return (open + rootPath).mapNotNull { ((it.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? DataNode)?.path }.toSet()
    }

    /** Drops the cached row sizes and measures the last row again (what a repaint after a change does). */
    fun remeasure() { tree.treeDidChange(); tree.getRowBounds(tree.rowCount - 1) }

    fun rowTexts(): List<String> = (0 until minOf(tree.rowCount, 40)).mapNotNull { r ->
        val node = tree.getPathForRow(r)?.lastPathComponent as? DefaultMutableTreeNode
        val data = node?.userObject as? DataNode ?: return@mapNotNull (node?.userObject as? MoreRow)?.let { m -> paged?.cuts?.firstOrNull { it.segments == m.segments }?.let(::rowText) }
        if (data.container) "${data.title} ${summaryOf(data, totalOf[data.path])}" else "${data.title}: ${data.value}"
    }

    fun viewWidth(): Int = scroll.viewport.width

    /** Where the last "more" row ends, in the viewport's coordinates (what a person sees of it). */
    fun moreRowRight(): Int {
        val node = moreNodes.lastOrNull() ?: return 0
        val path = TreePath(node.path)
        val b = tree.getPathBounds(path) ?: return 0
        val c = tree.cellRenderer.getTreeCellRendererComponent(tree, node, false, false, true, tree.getRowForPath(path), false)
        return b.x + c.preferredSize.width - scroll.viewport.viewPosition.x
    }

    fun scrollY(): Int = scroll.viewport.viewPosition.y

    fun scrollTo(y: Int) { scroll.viewport.viewPosition = java.awt.Point(0, y) }

    fun expandPaths(paths: Set<String>) {
        paths.forEach { p -> nodes[p]?.let { tree.expandPath(TreePath(it.path)) } }
    }

    /** The node at [segments] below [rootNode] (an array's by index, an object's by key), or null. */
    private fun nodeAt(rootNode: DefaultMutableTreeNode, segments: List<String>): DefaultMutableTreeNode? {
        var at: DefaultMutableTreeNode? = rootNode
        for (segment in segments) {
            val data = at?.userObject as? DataNode ?: return null
            at = when (data.kind) {
                NodeKind.ARRAY -> segment.toIntOrNull()?.let { i -> (0 until at.childCount).map { at.getChildAt(it) as DefaultMutableTreeNode }.filter { it.userObject is DataNode }.getOrNull(i) }
                else -> (0 until at.childCount).map { at.getChildAt(it) as DefaultMutableTreeNode }.firstOrNull { (it.userObject as? DataNode)?.key == segment }
            }
        }
        return at?.takeIf { it.userObject is DataNode }
    }

    private fun addMoreRows(rootNode: DefaultMutableTreeNode) {
        totals.forEach { (segments, total) -> nodeAt(rootNode, segments)?.let { totalOf[(it.userObject as DataNode).path] = total } }
        paged?.cuts?.forEach { cut ->
            val list = nodeAt(rootNode, cut.segments) ?: return@forEach
            val row = DefaultMutableTreeNode(MoreRow(cut.segments))
            list.add(row)
            moreNodes += row
        }
    }

    private fun selected(): DataNode? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? DataNode

    private fun copy(what: (DataNode) -> String) {
        selected()?.let { CopyPasteManager.getInstance().setContents(StringSelection(what(it))) }
    }

    private fun action(name: String, what: (DataNode) -> String) = object : DumbAwareAction(name) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) { e.presentation.isEnabled = selected() != null }
        override fun actionPerformed(e: AnActionEvent) = copy(what)
    }

    private fun build(node: DataNode): DefaultMutableTreeNode = DefaultMutableTreeNode(node).also { t ->
        nodes[node.path] = t
        node.children.forEach { t.add(build(it)) }
    }

    private class Renderer(private val cutOf: (MoreRow) -> io.yamsergey.dta.present.data.PagedValue.Cut?, private val totalOf: (DataNode) -> Int?, private val roomOf: (DefaultMutableTreeNode) -> Int = { Int.MAX_VALUE }) : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            ((value as? DefaultMutableTreeNode)?.userObject as? MoreRow)?.let { m ->
                val cut = cutOf(m) ?: return
                when {
                    cut.loading -> append(cut.loadingText, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    cut.error != null -> {
                        // D-292: the reason shrinks to what the view leaves, so "Try again" stays visible.
                        val metrics = tree.getFontMetrics(tree.font)
                        val tail = " · ${cut.errorAction}"
                        val room = (roomOf(value as DefaultMutableTreeNode) - metrics.stringWidth(tail) - JBUI.scale(40)).coerceAtLeast(JBUI.scale(60))
                        var text = cut.errorText
                        if (metrics.stringWidth(text) > room) { while (text.length > 1 && metrics.stringWidth("$text…") > room) text = text.dropLast(1); text += "…" }
                        append(text, SimpleTextAttributes.ERROR_ATTRIBUTES); append(" · ", SimpleTextAttributes.GRAYED_ATTRIBUTES); append(cut.errorAction, SimpleTextAttributes.LINK_ATTRIBUTES)
                    }
                    else -> { append(cut.moreText, SimpleTextAttributes.GRAYED_ATTRIBUTES); append(" · ", SimpleTextAttributes.GRAYED_ATTRIBUTES); append(cut.actionText, SimpleTextAttributes.LINK_ATTRIBUTES) }
                }
                return
            }
            val node = (value as? DefaultMutableTreeNode)?.userObject as? DataNode ?: return
            append(node.title, attributes(if (node.kind == NodeKind.ELEMENT) DefaultLanguageHighlighterColors.MARKUP_TAG else DefaultLanguageHighlighterColors.INSTANCE_FIELD))
            if (node.container) {
                append("  ${summaryOf(node, totalOf(node))}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                node.value?.let { append("  $it", valueAttributes(NodeKind.STRING)) }
            } else {
                append(": ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                append(node.value ?: "", valueAttributes(node.kind))
            }
        }
    }

    companion object {
        /**
         * How far in a node's row starts: its depth times the tree's indent. Never asks the tree for row bounds: those ask the renderer, which
         * is what asks here (a StackOverflowError that blanked the panel, seen in the robot IDE).
         */
        private fun indentOf(tree: JTree, node: DefaultMutableTreeNode): Int {
            val ui = tree.ui as? javax.swing.plaf.basic.BasicTreeUI
            val step = (ui?.leftChildIndent ?: JBUI.scale(7)) + (ui?.rightChildIndent ?: JBUI.scale(11))
            return node.level * step
        }

        /** A container's count: the app's true size when it cut the list ([total]), else what the node holds. */
        fun summaryOf(node: DataNode, total: Int?): String = when {
            total == null -> node.summary
            node.kind == NodeKind.OBJECT -> "{$total}"
            else -> "[$total]"
        }

        /** A "more" row as text: what it says and its action. */
        fun rowText(cut: io.yamsergey.dta.present.data.PagedValue.Cut): String = when {
            cut.loading -> cut.loadingText
            cut.error != null -> "${cut.errorText} · ${cut.errorAction}"
            else -> "${cut.moreText} · ${cut.actionText}"
        }

        fun valueKey(kind: NodeKind): TextAttributesKey = when (kind) {
            NodeKind.STRING, NodeKind.ATTRIBUTE -> DefaultLanguageHighlighterColors.STRING
            NodeKind.NUMBER -> DefaultLanguageHighlighterColors.NUMBER
            NodeKind.BOOLEAN, NodeKind.NULL -> DefaultLanguageHighlighterColors.KEYWORD
            NodeKind.ELEMENT -> DefaultLanguageHighlighterColors.MARKUP_TAG
            NodeKind.OBJECT, NodeKind.ARRAY -> DefaultLanguageHighlighterColors.IDENTIFIER
        }

        fun valueAttributes(kind: NodeKind) = attributes(valueKey(kind))

        fun attributes(key: TextAttributesKey): SimpleTextAttributes = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, foreground(key))

        /**
         * The colour the editor gives [key]: the scheme's own, else along the key's fallbacks as the
         * editor resolves it, else a fixed colour per kind (a scheme may define none of them).
         */
        fun foreground(key: TextAttributesKey): java.awt.Color {
            val scheme = EditorColorsManager.getInstance().globalScheme
            var k: TextAttributesKey? = key
            while (k != null) {
                (scheme.getAttributes(k)?.foregroundColor ?: k.defaultAttributes?.foregroundColor)?.let { return it }
                k = k.fallbackAttributeKey
            }
            return FALLBACK[key] ?: com.intellij.ui.JBColor.foreground()
        }

        private val FALLBACK = mapOf(
            DefaultLanguageHighlighterColors.STRING to com.intellij.ui.JBColor(0x067D17, 0x6AAB73),
            DefaultLanguageHighlighterColors.NUMBER to com.intellij.ui.JBColor(0x1750EB, 0x2AACB8),
            DefaultLanguageHighlighterColors.KEYWORD to com.intellij.ui.JBColor(0x0033B3, 0xCF8E6D),
            DefaultLanguageHighlighterColors.INSTANCE_FIELD to com.intellij.ui.JBColor(0x871094, 0xC77DBB),
            DefaultLanguageHighlighterColors.MARKUP_TAG to com.intellij.ui.JBColor(0x0033B3, 0xD5B778),
            DefaultLanguageHighlighterColors.MARKUP_ATTRIBUTE to com.intellij.ui.JBColor(0x174AD4, 0xBABABA),
        )
    }
}
