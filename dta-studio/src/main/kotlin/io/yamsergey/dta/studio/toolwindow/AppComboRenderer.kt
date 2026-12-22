package io.yamsergey.dta.studio.toolwindow

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.studio.ui.DtaColors
import io.yamsergey.dta.studio.ui.FitLabel
import java.awt.BorderLayout
import java.awt.Component
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListCellRenderer

/**
 * The app combo's cell (079): the package on the left, shortened to its last segments when the room is short, and the app's
 * mark (`paused`) whole at the right, in the caveat colour. The mark is asked for per package, so a running app has none.
 */
class AppComboRenderer(private val mark: (String) -> String?) : ListCellRenderer<String?> {
    private val pkgLabel = FitLabel(asTail = true)
    private val tail = JBLabel().apply { foreground = DtaColors.of("caveat"); border = JBUI.Borders.emptyLeft(8) }
    private val none = JBLabel().apply { foreground = JBColor.GRAY }
    private val cell = JPanel(BorderLayout()).apply {
        isOpaque = true
        add(pkgLabel, BorderLayout.CENTER)
        add(tail, BorderLayout.EAST)
    }

    override fun getListCellRendererComponent(list: JList<out String?>, value: String?, index: Int, selected: Boolean, focus: Boolean): Component {
        if (value == null) { none.text = "No app"; return none }
        pkgLabel.show(value)
        val m = mark(value)
        tail.text = m.orEmpty()
        tail.isVisible = m != null
        cell.background = if (selected) list.selectionBackground else list.background
        pkgLabel.foreground = if (selected) list.selectionForeground else list.foreground
        return cell
    }

    /** What the package label shows when the cell is [width] wide (tests and the bar's own measure). */
    fun shown(value: String, width: Int): String {
        getListCellRendererComponent(JList<String>(), value, -1, false, false)
        cell.setSize(width.coerceAtLeast(1), JBUI.scale(24)); cell.doLayout()
        return pkgLabel.text
    }

    fun markText(value: String): String = mark(value).orEmpty()
}
