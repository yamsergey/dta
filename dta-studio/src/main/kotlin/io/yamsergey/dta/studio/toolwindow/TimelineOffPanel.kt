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
        addActionListener { onTurnOn() }
    }
    private val recording = line("")
    private val state = EmptyState(TimelineOffText.TITLE, mascot = true)

    init {
        name = "timeline-off"
        state.hint = TimelineOffText.WHAT
        state.extra = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(centred(turnOn))
            add(Box.createVerticalStrut(JBUI.scale(10)))
            add(centred(line(TimelineOffText.COST)))
            add(centred(recording))
            add(Box.createVerticalStrut(JBUI.scale(6)))
            // The command is monospace and never breaks inside.
            add(centred(line(TimelineOffText.OFF_AGAIN, mono = TimelineOffText.COMMAND)))
        }
        add(state, BorderLayout.CENTER)
    }

    override fun addNotify() {
        super.addNotify()
        // The platform's default button (the blue one): Turn On is the one thing to do here.
        javax.swing.SwingUtilities.getRootPane(this)?.defaultButton = turnOn
    }

    /** [connected]: an app is connected, so recording starts now. */
    fun showConnection(connected: Boolean) {
        recording.text = html(TimelineOffText.recording(connected), null)
    }

    private fun centred(c: JComponent) = c.also { it.alignmentX = 0.5f }

    private fun line(text: String, mono: String? = null) = JBLabel(html(text, mono), SwingConstants.CENTER).apply {
        foreground = JBColor.GRAY
        accessibleContext.accessibleName = text + (mono ?: "")
    }

    private fun html(text: String, mono: String?): String {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
        val code = mono?.let { "<span style='font-family:monospace; white-space:nowrap'>${esc(it)}</span>" }.orEmpty()
        return "<html><body style='width: 280px; text-align: center'>${esc(text)}$code</body></html>"
    }
}
