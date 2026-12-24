package io.yamsergey.dta.studio.toolwindow

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.studio.timeline.TimelineOffText
import io.yamsergey.dta.studio.ui.EmptyState
import java.awt.BorderLayout
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Feature 080: what the Timeline tab shows while its switch is off: the plugin's empty state (mascot, what it is), Turn On,
 * what it costs, what starts when it is on, and how to turn it off again. [onTurnOn] sets the switch.
 */
class TimelineOffPanel(onTurnOn: () -> Unit) : JPanel(BorderLayout()) {
    private val turnOn = JButton(TimelineOffText.BUTTON).apply {
        name = "turn-on"
        // Drawn as the platform's default (blue) button; never the window's default button, so Enter elsewhere in the IDE does nothing here.
        putClientProperty(com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI.DEFAULT_STYLE_KEY, true)
        addActionListener { onTurnOn() }
    }
    private var bodyWidth = 280
    private val lines = mutableListOf<Pair<JBLabel, () -> String>>()
    private var connected = false
    private val recording = line("") { html(TimelineOffText.recording(connected), null) }
    private val state = EmptyState(TimelineOffText.TITLE, mascot = true)

    init {
        name = "timeline-off"
        state.hint = TimelineOffText.WHAT
        state.extra = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(centred(turnOn))
            add(Box.createVerticalStrut(JBUI.scale(10)))
            add(centred(line(TimelineOffText.COST) { html(TimelineOffText.COST, null) }))
            add(centred(recording))
            add(Box.createVerticalStrut(JBUI.scale(6)))
            // The command is monospace and never breaks inside.
            add(centred(line(TimelineOffText.OFF_AGAIN + TimelineOffText.COMMAND) { html(TimelineOffText.OFF_AGAIN, TimelineOffText.COMMAND) }))
        }
        add(state, BorderLayout.CENTER)
        addComponentListener(object : java.awt.event.ComponentAdapter() {
            // The lines use the room the pane has (to 440 px), a margin each side: at 900 px the cost is one line, at 420 px nothing is cut.
            override fun componentResized(e: java.awt.event.ComponentEvent?) {
                val room = ((width - JBUI.scale(32)).coerceIn(JBUI.scale(200), JBUI.scale(440))) * 72 / 96
                if (room != bodyWidth) { bodyWidth = room; lines.forEach { (l, h) -> l.text = h() } }
            }
        })
    }

    /** [connected]: an app is connected, so recording starts now. */
    fun showConnection(connected: Boolean) {
        this.connected = connected
        recording.text = html(TimelineOffText.recording(connected), null)
    }

    private fun centred(c: JComponent) = c.also { it.alignmentX = 0.5f }

    private fun line(name: String, html: (() -> String)? = null) = JBLabel("", SwingConstants.CENTER).apply {
        foreground = JBColor.GRAY
        accessibleContext.accessibleName = name
        if (html != null) { text = html(); lines += this to html }
    }

    private fun html(text: String, mono: String?): String {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
        val code = mono?.let { "<span style='font-family:monospace; white-space:nowrap'>${esc(it)}</span>" }.orEmpty()
        return "<html><body style='width: ${bodyWidth}px; text-align: center'>${esc(text)}$code</body></html>"
    }
}
