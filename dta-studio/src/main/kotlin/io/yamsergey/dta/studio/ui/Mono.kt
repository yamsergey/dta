package io.yamsergey.dta.studio.ui

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.util.ui.UIUtil
import java.awt.Font

/** Feature 075 rule 3: the font the app's data is set in (names, cells, classes, paths), the editor's own, at the label size. */
fun monoFont(size: Int = UIUtil.getLabelFont().size, style: Int = Font.PLAIN): Font =
    UIUtil.getFontWithFallback(EditorColorsManager.getInstance().globalScheme.editorFontName, style, size)

/**
 * Feature 075 rule 3: a table whose cells are the app's data, drawn in the mono font. The IDE's look-and-feel renderers
 * set their own font per cell (seen in the robot IDE), so the font is set on every prepared renderer.
 */
class MonoTable(model: javax.swing.table.TableModel) : com.intellij.ui.table.JBTable(model) {
    /** Feature 079: called as the table is laid out, to fit its columns to the window it now has (TableWidths). */
    var onLayout: (() -> Unit)? = null

    /** Feature 079: the header's tip for the pointer's point (null: none). Asked at every move by the tooltip manager. */
    var headerTip: ((java.awt.event.MouseEvent) -> String?)? = null

    // JBTable's own header class (the IDE look: borders, hover, sort marks, expandable headers), with the tip for the point.
    /** Feature 079: the one fit of a column, run by a double-click on its border in place of the header's own pack (TableWidths). */
    var columnPack: ((Int) -> Unit)? = null

    override fun createDefaultTableHeader(): javax.swing.table.JTableHeader = object : JBTableHeader() {
        override fun getToolTipText(event: java.awt.event.MouseEvent): String? = headerTip?.let { it(event) } ?: super.getToolTipText(event)
        override fun packColumn(column: Int) { columnPack?.let { it(column) } ?: super.packColumn(column) }
    }

    // The IDE replaces a UI-resource font when the look and feel updates; a plain one stays the mono font.
    override fun updateUI() {
        super.updateUI()
        font = monoFont().deriveFont(java.awt.Font.PLAIN)
    }

    override fun doLayout() {
        onLayout?.invoke()
        super.doLayout()
    }

    override fun prepareRenderer(renderer: javax.swing.table.TableCellRenderer, row: Int, column: Int): java.awt.Component =
        super.prepareRenderer(renderer, row, column).also { it.font = monoFont() }
}
