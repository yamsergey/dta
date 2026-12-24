package io.yamsergey.dta.studio.toolwindow

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.studio.timeline.TimelineOffText
import java.awt.Component
import java.awt.Container
import javax.swing.AbstractButton
import javax.swing.JLabel

/** Feature 080: the Timeline tab while the switch is off: the texts as approved, a Turn On button, nothing clipped at 900 and 420 px. */
class TimelineOffPanelTest : BasePlatformTestCase() {
    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap { all(it) } ?: emptyList())
    private fun texts(c: Component) = all(c).filterIsInstance<JLabel>().filter { it.isVisible }
        .map { it.text.replace(Regex("<[^>]*>"), "").replace("&nbsp;", " ").trim() }.filter { it.isNotEmpty() }

    private fun lay(p: TimelineOffPanel, w: Int, h: Int = 500) {
        p.setSize(w, h); p.doLayout()
        p.dispatchEvent(java.awt.event.ComponentEvent(p, java.awt.event.ComponentEvent.COMPONENT_RESIZED))
        all(p).filterIsInstance<Container>().forEach { it.doLayout() }
    }

    fun `test it says the approved texts with an app connected`() {
        val p = TimelineOffPanel {}
        p.showConnection(connected = true)
        val t = texts(p)
        assertTrue(t.toString(), TimelineOffText.TITLE in t)
        assertTrue(t.toString(), TimelineOffText.WHAT in t)
        assertTrue(t.toString(), TimelineOffText.COST in t)
        assertTrue(t.toString(), TimelineOffText.recording(true) in t)
        assertFalse(t.toString(), TimelineOffText.recording(false) in t)
        assertEquals(TimelineOffText.OFF_AGAIN + TimelineOffText.COMMAND, t.single { it.startsWith("Off again in Settings") })
    }

    fun `test with no app connected the recording line says when it starts`() {
        val p = TimelineOffPanel {}
        p.showConnection(connected = false)
        val t = texts(p)
        assertTrue(t.toString(), TimelineOffText.recording(false) in t)
        assertFalse(t.toString(), TimelineOffText.recording(true) in t)
    }

    fun `test Turn On asks once per click`() {
        var asked = 0
        val p = TimelineOffPanel { asked++ }
        val button = all(p).filterIsInstance<AbstractButton>().single()
        assertEquals(TimelineOffText.BUTTON, button.text)
        button.doClick()
        assertEquals(1, asked)
    }

    fun `test Turn On looks like the default button but is not the window's default button`() {
        val p = TimelineOffPanel {}
        val root = javax.swing.JRootPane()
        root.contentPane.add(p)
        val button = all(p).filterIsInstance<javax.swing.JButton>().single { it.text == TimelineOffText.BUTTON }
        assertTrue(com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI.isDefaultButton(button))
        assertNull(root.defaultButton)
    }

    fun `test nothing is clipped at 900 and at 420 px`() {
        for (w in listOf(900, 420)) {
            val p = TimelineOffPanel {}
            p.showConnection(connected = false)
            lay(p, w)
            for (c in all(p).filter { it !== p && it.isVisible && it.width > 0 }) {
                val at = javax.swing.SwingUtilities.convertPoint(c.parent, c.location, p)
                assertTrue("$w: ${c.javaClass.simpleName} $at ${c.size}", at.x >= 0 && at.x + c.width <= w)
            }
        }
    }
}
