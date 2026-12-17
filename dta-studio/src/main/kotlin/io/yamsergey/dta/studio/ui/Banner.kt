package io.yamsergey.dta.studio.ui

import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.present.context.Banner
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JPanel

/**
 * A whole-view statement in the IDE's banner layout (surfaces.md): glyph and text in the
 * statement's colour on its tint, cause and next step, an optional action. Never dismissible.
 */
class BannerPanel : JPanel(BorderLayout()) {
    private val text = JBLabel()
    private val actions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(8), 0)).apply { isOpaque = false }
    private var onAction: (String) -> Unit = {}
    private var banner: Banner? = null
    private var shownShort: Boolean? = null

    init {
        border = JBUI.Borders.empty(6, 12)
        add(text, BorderLayout.CENTER)
        add(actions, BorderLayout.EAST)
        isVisible = false
    }

    fun onAction(handler: (String) -> Unit) { onAction = handler }

    fun show(banner: Banner?) {
        this.banner = banner
        shownShort = null
        isVisible = banner != null
        actions.removeAll()
        banner ?: return
        background = DtaColors.tint(banner.kind)
        text.foreground = DtaColors.text(banner.kind)
        render()
        banner.action?.let { name -> actions.add(ActionLink(name) { onAction(name) }) }
        revalidate()
        repaint()
    }

    // Feature 075 (H3): a narrow window gets the statement in one line when there is one.
    private fun render() {
        val b = banner ?: return
        val short = b.short != null && NavMode.narrow(JBUI.unscale(width))
        if (shownShort == short) return
        shownShort = short
        text.text = "<html>${b.kind.glyph} ${escape(if (short) b.short!! else b.text)}</html>"
    }

    override fun doLayout() {
        render()
        super.doLayout()
    }

    // Feature 075 (H2): a library coordinate is one word; it never breaks across lines.
    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(COORDINATE, "<nobr>$1</nobr>")

    private companion object {
        val COORDINATE = Regex("""([a-z][\w.]*:[\w.-]+)""")
    }
}
