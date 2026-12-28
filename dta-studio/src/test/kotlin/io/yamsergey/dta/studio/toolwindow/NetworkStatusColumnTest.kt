package io.yamsergey.dta.studio.toolwindow

import com.intellij.util.ui.JBUI
import javax.swing.JTable
import javax.swing.table.DefaultTableModel
import kotlin.test.Test
import kotlin.test.assertTrue

class NetworkStatusColumnTest {
    /** DELTA12: a closed socket's status ("closed 1000") was cut at its column's edge, at every width of the tool window. */
    @Test
    fun `the Status column is as wide as a socket's longest usual status`() {
        val table = JTable(DefaultTableModel(NetworkPanel.COLUMNS.map { it.title }.toTypedArray(), 0))
        NetworkPanel.sizeColumns(table)
        val bold = table.getFontMetrics(table.font.deriveFont(java.awt.Font.BOLD))
        val column = table.columnModel.getColumn(2)
        // The cell draws its text inside a padding of its own, which the column's room includes.
        for (status in listOf("101 · open", "closed 1000", "closed 1006", "connecting")) {
            assertTrue(column.minWidth >= bold.stringWidth(status) + JBUI.scale(16), "$status: ${bold.stringWidth(status)} in ${column.minWidth}")
        }
    }
}
