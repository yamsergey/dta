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
