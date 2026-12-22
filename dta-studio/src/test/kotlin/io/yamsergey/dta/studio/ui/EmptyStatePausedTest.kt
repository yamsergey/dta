package io.yamsergey.dta.studio.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import javax.swing.JLabel

/** 079 US6: the empty state may carry the mascot above its sentence and a second, grey line; both wrap in a narrow pane. */
class EmptyStatePausedTest : BasePlatformTestCase() {
    private fun lay(e: EmptyState, w: Int) {
        e.setSize(w, 300); e.doLayout()
        e.dispatchEvent(java.awt.event.ComponentEvent(e, java.awt.event.ComponentEvent.COMPONENT_RESIZED))
        e.doLayout()
    }

    fun `test no mascot and no hint unless asked`() {
        val e = EmptyState("Nothing here.")
        assertFalse(e.mascotShown)
        assertEquals("", e.hint)
        assertEquals(1, e.components.filterIsInstance<JLabel>().count { it.isVisible && it.text.isNotEmpty() })
    }

    fun `test the mascot and the hint come with the sentence`() {
        val e = EmptyState("The app is paused by Android in the background. Its objects come back when you open the app.", mascot = true)
        e.hint = "Network history stays readable meanwhile."
        assertTrue(e.mascotShown)
        assertNotNull(e.mascotIcon)
        assertEquals("Network history stays readable meanwhile.", e.hint)
    }

    fun `test it wraps inside 420 px and 900 px, the mascot above the text, nothing cut`() {
        for (w in listOf(420, 900)) {
            val e = EmptyState("The app is paused by Android in the background. Its screen and views come back when you open the app.", mascot = true)
            e.hint = "Network history stays readable meanwhile."
            lay(e, w)
            for (c in e.components) assertTrue("$w: ${c.bounds}", c.x >= 0 && c.x + c.width <= w && c.preferredSize.width <= w)
            val icon = e.components.first { it is JLabel && (it as JLabel).icon != null }
            val text = e.components.first { it is JLabel && (it as JLabel).icon == null && it.text.contains("paused") }
            assertTrue("$w: mascot above text", icon.y + icon.height <= text.y)
        }
    }

    /** 079 D6: with no room for the mascot and the text, the mascot goes; nothing is ever clipped. */
    fun `test the mascot is dropped when the pane is too short for it and the text`() {
        val text = "The app is paused by Android in the background. Its screen and views come back when you open the app."
        val e = EmptyState(text, mascot = true)
        e.hint = "Network history stays readable meanwhile."
        e.setSize(420, 90); e.doLayout()
        e.dispatchEvent(java.awt.event.ComponentEvent(e, java.awt.event.ComponentEvent.COMPONENT_RESIZED)); e.doLayout()
        assertFalse("short pane: no mascot", e.mascotShown)
        for (c in e.components.filter { it.isVisible }) assertTrue("${c.bounds}", c.y >= 0 && c.y + c.height <= 90)
        e.setSize(420, 400); e.doLayout()
        e.dispatchEvent(java.awt.event.ComponentEvent(e, java.awt.event.ComponentEvent.COMPONENT_RESIZED)); e.doLayout()
        assertTrue("room again: the mascot is back", e.mascotShown)
        for (c in e.components.filter { it.isVisible }) assertTrue("${c.bounds}", c.y >= 0 && c.y + c.height <= 400)
    }

    /** P2: as in the window, a resize is the only thing that lays it out again: the mascot's label must have grown to its icon, not stay at the size it had. */
    fun `test the mascot label is as tall as its icon after a resize alone, at 440 px`() {
        for (h in listOf(500, 696)) {
            val e = EmptyState("The app is paused by Android in the background. Its screen and views come back when you open the app.", mascot = true)
            e.hint = "Network history stays readable meanwhile."
            e.setSize(440, h)
            e.dispatchEvent(java.awt.event.ComponentEvent(e, java.awt.event.ComponentEvent.COMPONENT_RESIZED))
            val label = e.components.filterIsInstance<JLabel>().first { it.icon != null }
            assertTrue("$h: shown", e.mascotShown)
            assertTrue("$h: label ${label.bounds} holds the icon ${label.icon.iconWidth}x${label.icon.iconHeight}", label.height >= label.icon.iconHeight && label.width >= label.icon.iconWidth && label.y >= 0)
        }
    }
}
