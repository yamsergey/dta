package io.yamsergey.dta.studio.network

import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.present.network.DataGraph
import io.yamsergey.dta.present.network.DataNode
import io.yamsergey.dta.present.network.GraphCard
import io.yamsergey.dta.present.network.GraphCut
import io.yamsergey.dta.present.network.GraphLayout
import io.yamsergey.dta.present.network.GraphRow
import io.yamsergey.dta.present.network.GraphStyle
import io.yamsergey.dta.present.network.NodeKind
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.CubicCurve2D
import java.awt.geom.Point2D
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JPanel
import kotlin.math.max
import kotlin.math.min

/**
 * The body as a graph of cards, left to right (feature 022, US3): a card per shown object, array
 * or element, an arrow from a row to its nested value's card. Click a nested row to expand or
 * collapse it, "+N more" to show all rows; drag to pan, Ctrl/Cmd+wheel to zoom, Fit. The layout
 * is [GraphLayout]'s; this class only draws it. [onSelect] hears the selected row's path.
 */
class BodyGraph(
    private val root: DataNode,
    /** D-270: the lists the app cut; each one's card ends with a row that reads the next page ([onRead] hears its index in [PagedValue.cuts]). */
    private val paged: io.yamsergey.dta.present.data.PagedValue? = null,
    private val onRead: (Int) -> Unit = {},
    /** D-300: the app's true size of lists and maps the app cut: the row that opens one says it. */
    totals: List<Pair<List<String>, Int>> = emptyList(),
    private val onSelect: (String) -> Unit,
) : JPanel(BorderLayout()) {
    private val style = GraphStyle(
        titleHeight = JBUI.scale(24), rowHeight = JBUI.scale(20), padding = JBUI.scale(8), gapX = JBUI.scale(56), gapY = JBUI.scale(16),
        minWidth = JBUI.scale(96), maxWidth = JBUI.scale(360),
    )
    private val font: Font = EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN).let { it.deriveFont(JBUI.scaleFontSize(it.size2D.coerceAtMost(13f)).toFloat()) }
    private val bold = font.deriveFont(Font.BOLD)
    private val parents = HashMap<String, String>()
    private var expanded: Set<String> = GraphLayout.defaultExpanded(root)
    private var graph: DataGraph = DataGraph(emptyList(), emptyList(), 0, 0)
    private var selected: String? = null
    /** The card whose cut row was pressed last: while its read runs, or once it failed, the row stays on the canvas. */
    private var held: String? = null
    private val note = JBLabel().apply { foreground = JBColor.GRAY }
    internal val noteText: String get() = note.text
    private val canvas = Canvas()

    /** What is open, chosen and in view, for the graph built again when more of the value was read. */
    internal class State(val expanded: Set<String>, val selected: String?, val held: String?, val scale: Double, val dx: Double, val dy: Double, val placed: Boolean, val moved: Pair<Double, Double>)

    internal fun state() = canvas.state()

    internal fun restore(state: State) {
        expanded = state.expanded
        selected = state.selected
        held = state.held
        canvas.restore(state)
        relayout(null)
        keepCut()
    }

    /** A read began or failed: the value is the same, the cut rows say other words. */
    internal fun refreshCuts() {
        relayout(null)
        keepCut()
    }

    /**
     * D-403: brings the held cut row back onto the canvas, by no more than it takes, while it says a read or a failure.
     * D-417: once it says neither (read, or all read), the graph goes back where it stood.
     */
    private fun keepCut() {
        val path = held ?: return
        val cut = cutAt(path)?.let { paged!!.cuts[it] }
        if (cut != null && (cut.loading || cut.error != null)) canvas.keep(path) else canvas.putBack()
    }

    /** The cut list whose card is at [path], as it stands now (its index in [PagedValue.cuts]). */
    private fun cutAt(path: String): Int? = paged?.cuts?.indexOfFirst { root.at(it.segments)?.path == path }?.takeIf { it >= 0 }

    private fun cutText(node: DataNode): GraphCut? = cutAt(node.path)?.let { paged!!.cuts[it] }?.let {
        when {
            it.loading -> GraphCut(it.loadingText, null)
            it.error != null -> GraphCut(it.errorText, it.errorAction)
            else -> GraphCut("${it.read} of ${it.total} read", it.actionText)
        }
    }

    init {
        totals.forEach { (segments, total) -> root.at(segments)?.realSize = total }
        fun index(n: DataNode) { n.children.forEach { parents[it.path] = n.path; index(it) } }
        index(root)
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(2))).apply {
            add(ActionLink("Fit") { canvas.fit() })
            add(ActionLink("+") { canvas.zoomBy(1.25, null) })
            add(ActionLink("−") { canvas.zoomBy(0.8, null) })
            add(ActionLink("Expand all") {
                val all = GraphLayout.expandAll(root)
                expanded = all.paths
                relayout(if (all.truncated) "Expanded the first ${GraphLayout.MAX_CARDS} cards; click a collapsed row to open more." else null)
                canvas.fit()
            })
            add(ActionLink("Collapse all") { expanded = emptySet(); relayout(null); canvas.fit() })
            add(note)
        }
        add(bar, BorderLayout.NORTH)
        add(canvas, BorderLayout.CENTER)
        relayout(null)
    }

    /** Shows the node at [path] (expanding what hides it) as selected, without telling [onSelect]. */
    fun select(path: String) {
        var p: String? = parents[path]
        val open = HashSet(expanded)
        // A card for the path itself when it is a container, and for every ancestor under the root.
        val node = find(root, path)
        if (node?.container == true && path != root.path) open += path
        while (p != null && p != root.path) { open += p; p = parents[p] }
        if (open != expanded) { expanded = open; relayout(null) }
        selected = path
        canvas.reveal(path)
        canvas.repaint()
    }

    private fun find(n: DataNode, path: String): DataNode? =
        if (n.path == path) n else n.children.firstOrNull { path == it.path || (path.startsWith(it.path) && path[it.path.length] in "./[") }?.let { find(it, path) }

    private fun relayout(message: String?) {
        val metrics = canvas.getFontMetrics(font)
        val titles = canvas.getFontMetrics(bold)
        // As it is drawn: a row that opens has ▸ before its summary, a title is bold and has its kind after it.
        graph = GraphLayout.layout(root, expanded, { metrics.stringWidth("$it▸ ") }, style, measureTitle = { title, kind -> titles.stringWidth(titleText(title, kind)) }, cut = ::cutText,
            cutRoom = { node -> node.realSize?.let { "$it of $it read · Show next ${io.yamsergey.dta.present.data.PagedValue.PAGE}" } })
        note.text = message ?: "${io.yamsergey.dta.present.Units.count(graph.cards.size, "card")} · click a row with { } [ ] < > to open or close it"
        canvas.repaint()
    }

    internal fun rowTexts(): List<String> = graph.cards.firstOrNull()?.rows.orEmpty().map { if (it.key.isEmpty()) it.text else "${it.key}: ${it.text}" }

    /** The first card's cut row as it is drawn (its card's width); null without one. */
    internal fun drawnCutRow(): String? = graph.cards.firstOrNull()?.let { c -> c.rows.firstOrNull { it.cut }?.let { drawn(it, c.width - 2 * style.padding, canvas.getFontMetrics(font)) } }

    private fun drawn(row: GraphRow, room: Int, fm: java.awt.FontMetrics): String = GraphLayout.fitRow(row.text, row.tail, room, fm::stringWidth)

    internal fun cardWidth(): Int? = graph.cards.firstOrNull()?.width

    internal fun cardWidth(path: String): Int? = graph.cards.firstOrNull { it.path == path }?.width

    /** Whether the cut row last pressed (else the first card's) is wholly on the canvas. */
    internal fun cutRowInView(): Boolean = canvas.cutRect(held ?: graph.cards.first().path)?.let { java.awt.Rectangle(0, 0, canvas.width, canvas.height).contains(it) } == true

    /** The words of the cut row last pressed. */
    internal fun heldCutRow(): String? = held?.let { graph.card(it) }?.rows?.firstOrNull { it.cut }?.text

    /** Where the graph stands on the canvas. */
    internal fun viewOffset(): Pair<Double, Double> = canvas.state().let { it.dx to it.dy }

    /** Zoom and position. */
    internal fun view(): Triple<Double, Double, Double> = canvas.state().let { Triple(it.scale, it.dx, it.dy) }

    internal fun zoom(factor: Double) = canvas.zoomBy(factor, null)

    internal fun cardPaths(): List<String> = graph.cards.map { it.path }

    internal fun press(text: String) {
        graph.cards.asSequence().flatMap { it.rows }.firstOrNull { (if (it.key.isEmpty()) it.text else "${it.key}: ${it.text}") == text }?.let(::press)
    }

    private fun press(row: GraphRow) {
        if (row.cut) {
            held = row.path
            cutAt(row.path)?.takeIf { !paged!!.cuts[it].loading }?.let(onRead)
            return
        }
        when {
            row.more > 0 -> { expanded = GraphLayout.toggle(expanded, GraphLayout.moreKey(row.path)); relayout(null) }
            row.container -> { expanded = GraphLayout.toggle(expanded, row.path); relayout(null) }
        }
        if (row.more == 0) { selected = row.path; onSelect(row.path) }
        canvas.repaint()
    }

    private fun titleText(title: String, kind: NodeKind): String =
        "$title  ${when (kind) { NodeKind.ARRAY -> "[ ]"; NodeKind.OBJECT -> "{ }"; else -> "" }}".trim()

    /** Each card's title as drawn, the width it needs and the width the card gives it. */
    internal fun titleRoom(): List<Triple<String, Int, Int>> {
        val titles = canvas.getFontMetrics(bold)
        return graph.cards.map { c -> titleText(c.title, c.kind).let { Triple(it, titles.stringWidth(it), c.width - 2 * style.padding) } }
    }

    private inner class Canvas : JComponent() {
        private var scale = 1.0
        private var dx = JBUI.scale(16).toDouble()
        private var dy = JBUI.scale(16).toDouble()
        private var drag: Point2D.Double? = null
        private var fitted = false
        /** How far [keep] moved the graph from where it stood; forgotten once someone else moves it. */
        private var movedX = 0.0
        private var movedY = 0.0

        private fun stays() { movedX = 0.0; movedY = 0.0 }

        fun putBack() {
            if (movedX == 0.0 && movedY == 0.0) return
            dx -= movedX
            dy -= movedY
            stays()
            repaint()
        }

        init {
            isOpaque = true
            val mouse = object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) { drag = Point2D.Double(e.x.toDouble(), e.y.toDouble()); requestFocusInWindow() }
                override fun mouseReleased(e: MouseEvent) { drag = null; cursor = Cursor.getDefaultCursor() }
                override fun mouseDragged(e: MouseEvent) {
                    val d = drag ?: return
                    cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                    stays()
                    dx += e.x - d.x; dy += e.y - d.y
                    drag = Point2D.Double(e.x.toDouble(), e.y.toDouble())
                    repaint()
                }
                override fun mouseClicked(e: MouseEvent) { click(e) }
                override fun mouseMoved(e: MouseEvent) {
                    val hit = hit(e)
                    cursor = if (hit != null && (hit.second.container || hit.second.more > 0 || hit.second.cut)) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
                    toolTipText = hit?.second?.let { if (it.more > 0) "Show all rows" else if (it.cut) it.text else it.path }
                }
                override fun mouseWheelMoved(e: MouseWheelEvent) {
                    if (e.isControlDown || e.isMetaDown) zoomBy(if (e.preciseWheelRotation < 0) 1.1 else 1 / 1.1, Point2D.Double(e.x.toDouble(), e.y.toDouble()))
                    else {
                        val step = e.preciseWheelRotation * JBUI.scale(30)
                        stays()
                        if (e.isShiftDown) dx -= step else dy -= step
                        repaint()
                    }
                }
            }
            addMouseListener(mouse)
            addMouseMotionListener(mouse)
            addMouseWheelListener(mouse)
        }

        fun state() = State(expanded, selected, held, scale, dx, dy, fitted, movedX to movedY)

        fun restore(state: State) {
            scale = state.scale
            dx = state.dx
            dy = state.dy
            fitted = state.placed
            movedX = state.moved.first
            movedY = state.moved.second
        }

        fun keep(path: String) {
            if (width == 0 || height == 0) return
            val row = cutRect(path) ?: return
            val down = if (row.y + row.height > height) height - (row.y + row.height) else if (row.y < 0) -row.y else 0
            // The whole row, its action at the end too (D-401); of a row wider than the canvas, the end with the action.
            val right = if (row.x + row.width > width) width - (row.x + row.width) else if (row.x < 0 && row.width <= width) -row.x else 0
            dx += right
            dy += down
            movedX += right
            movedY += down
            repaint()
        }

        override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
            val before = this.height
            super.setBounds(x, y, width, height)
            if (height != before) keepCut()
        }

        /** The cut row of the card at [path], in canvas pixels. */
        fun cutRect(path: String): java.awt.Rectangle? {
            val card = graph.card(path) ?: return null
            val i = card.rows.indexOfFirst { it.cut }.takeIf { it >= 0 } ?: return null
            val top = dy + (card.y + style.titleHeight + i * style.rowHeight) * scale
            return java.awt.Rectangle((dx + card.x * scale).toInt(), kotlin.math.floor(top).toInt(), (card.width * scale).toInt(), kotlin.math.ceil(style.rowHeight * scale).toInt())
        }

        fun zoomBy(factor: Double, at: Point2D.Double?) {
            val p = at ?: Point2D.Double(width / 2.0, height / 2.0)
            val next = (scale * factor).coerceIn(0.1, 3.0)
            stays()
            // Keep the point under the cursor where it is.
            dx = p.x - (p.x - dx) * next / scale
            dy = p.y - (p.y - dy) * next / scale
            scale = next
            repaint()
        }

        fun fit() {
            if (width == 0 || graph.cards.isEmpty()) return
            stays()
            val margin = JBUI.scale(16)
            scale = min(1.0, min((width - 2.0 * margin) / max(1, graph.width), (height - 2.0 * margin) / max(1, graph.height))).coerceAtLeast(0.1)
            dx = margin.toDouble(); dy = margin.toDouble()
            if (graph.height * scale < height - 2 * margin) dy = (height - graph.height * scale) / 2
            repaint()
        }

        /** Fit when that keeps the text readable; otherwise full size, the root at the left, middle high. */
        fun start() {
            if (width == 0 || graph.cards.isEmpty()) return
            fit()
            if (scale >= 0.6) return
            val root = graph.cards.first()
            scale = 1.0
            dx = JBUI.scale(16).toDouble()
            dy = (height / 2.0 - (root.y + root.height / 2.0)).coerceAtMost(JBUI.scale(16).toDouble())
            repaint()
        }

        fun reveal(path: String) {
            val card = graph.cards.firstOrNull { c -> c.path == path || c.rows.any { it.path == path } } ?: return
            val cx = card.x + card.width / 2.0
            val cy = card.y + card.height / 2.0
            if (width == 0) return
            val sx = dx + cx * scale
            val sy = dy + cy * scale
            if (sx !in 0.0..width.toDouble() || sy !in 0.0..height.toDouble()) {
                stays()
                dx = width / 2.0 - cx * scale
                dy = height / 2.0 - cy * scale
            }
        }

        private fun hit(e: MouseEvent): Pair<GraphCard, GraphRow>? {
            val x = (e.x - dx) / scale
            val y = (e.y - dy) / scale
            val card = graph.cards.firstOrNull { x >= it.x && x <= it.x + it.width && y >= it.y && y <= it.y + it.height } ?: return null
            val i = ((y - card.y - style.titleHeight) / style.rowHeight).toInt()
            if (y < card.y + style.titleHeight || i !in card.rows.indices) return null
            return card to card.rows[i]
        }

        private fun click(e: MouseEvent) {
            val (_, row) = hit(e) ?: return
            press(row)
        }

        override fun paintComponent(g: Graphics) {
            if (!fitted && width > 0) { fitted = true; start() }
            val g2 = g.create() as Graphics2D
            try {
                g2.color = EditorColorsManager.getInstance().globalScheme.defaultBackground
                g2.fillRect(0, 0, width, height)
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                // Text as the editor draws it; no platform helper, so no API that a newer IDE drops.
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
                g2.translate(dx, dy)
                g2.scale(scale, scale)
                paintEdges(g2)
                graph.cards.forEach { paintCard(g2, it) }
            } finally {
                g2.dispose()
            }
        }

        private fun paintEdges(g: Graphics2D) {
            g.color = JBColor.namedColor("Component.borderColor", JBColor.GRAY)
            g.stroke = BasicStroke(JBUI.scale(1).toFloat() * 1.2f)
            graph.edges.forEach { edge ->
                val from = graph.card(edge.from) ?: return@forEach
                val to = graph.card(edge.to) ?: return@forEach
                val x1 = (from.x + from.width).toDouble()
                val y1 = from.y + style.titleHeight + edge.row * style.rowHeight + style.rowHeight / 2.0
                val x2 = to.x.toDouble()
                val y2 = to.y + style.titleHeight / 2.0
                val mid = (x1 + x2) / 2
                g.draw(CubicCurve2D.Double(x1, y1, mid, y1, mid, y2, x2, y2))
                g.fillOval(x1.toInt() - 3, y1.toInt() - 3, 6, 6)
            }
        }

        private fun paintCard(g: Graphics2D, c: GraphCard) {
            val scheme = EditorColorsManager.getInstance().globalScheme
            val arc = JBUI.scale(10).toDouble()
            val shape = RoundRectangle2D.Double(c.x.toDouble(), c.y.toDouble(), c.width.toDouble(), c.height.toDouble(), arc, arc)
            g.color = JBColor.namedColor("Panel.background", UIUtil.getPanelBackground())
            g.fill(shape)
            // The title band says what the card is.
            val accent = color(if (c.kind == NodeKind.ELEMENT) DefaultLanguageHighlighterColors.MARKUP_TAG else DefaultLanguageHighlighterColors.INSTANCE_FIELD)
            val oldClip = g.clip
            g.clip(shape)
            g.color = blend(accent, scheme.defaultBackground, 0.18)
            g.fillRect(c.x, c.y, c.width, style.titleHeight)
            if (c.rows.any { it.path == selected } || c.path == selected) {
                c.rows.indexOfFirst { it.path == selected && !it.cut }.takeIf { it >= 0 }?.let { i ->
                    g.color = UIUtil.getListSelectionBackground(false)
                    g.fillRect(c.x, c.y + style.titleHeight + i * style.rowHeight, c.width, style.rowHeight)
                }
            }
            val text = c.x + style.padding
            val fm = g.getFontMetrics(font)
            val baseline = (style.rowHeight + fm.ascent - fm.descent) / 2
            g.font = bold
            g.color = accent
            g.drawString(clip(titleText(c.title, c.kind), c.width - 2 * style.padding, g.getFontMetrics(bold)), text, c.y + (style.titleHeight + fm.ascent - fm.descent) / 2)
            g.font = font
            c.rows.forEachIndexed { i, row ->
                val top = c.y + style.titleHeight + i * style.rowHeight
                var x = text
                val room = c.width - 2 * style.padding
                if (row.more > 0 || row.cut) {
                    g.color = if (row.cut && cutAt(row.path)?.let { paged!!.cuts[it].error } != null) JBColor.RED else JBColor.namedColor("Link.activeForeground", JBColor.BLUE)
                    g.drawString(drawn(row, room, fm), x, top + baseline)
                    return@forEachIndexed
                }
                val key = if (row.key.isEmpty() || row.key.startsWith("[")) row.key else "${row.key}:"
                g.color = color(if (row.kind == NodeKind.ATTRIBUTE || row.kind == NodeKind.ELEMENT && !row.container) DefaultLanguageHighlighterColors.MARKUP_ATTRIBUTE else DefaultLanguageHighlighterColors.INSTANCE_FIELD)
                g.drawString(clip(key, room, fm), x, top + baseline)
                if (key.isNotEmpty()) x += fm.stringWidth("$key ")
                val value = if (row.container) "${if (row.expanded) "▾" else "▸"} ${row.text}" else row.text
                g.color = if (row.container) JBColor.GRAY else color(BodyTree.valueKey(row.kind))
                g.drawString(clip(value, room - (x - text), fm), x, top + baseline)
            }
            g.clip = oldClip
            g.color = JBColor.namedColor("Component.borderColor", JBColor.GRAY)
            g.stroke = BasicStroke(1f)
            g.draw(shape)
        }

        private fun clip(s: String, room: Int, fm: java.awt.FontMetrics): String {
            if (room <= 0) return ""
            if (fm.stringWidth(s) <= room) return s
            var end = s.length
            while (end > 0 && fm.stringWidth(s.substring(0, end) + "…") > room) end--
            return s.substring(0, end) + "…"
        }

        private fun color(key: com.intellij.openapi.editor.colors.TextAttributesKey): Color = BodyTree.foreground(key)

        private fun blend(a: Color, b: Color, t: Double) = Color(
            (a.red * t + b.red * (1 - t)).toInt(), (a.green * t + b.green * (1 - t)).toInt(), (a.blue * t + b.blue * (1 - t)).toInt(),
        )
    }
}
