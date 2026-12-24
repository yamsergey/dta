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
            val icon = e.components.first { it.name == "mascot" }
            val text = e.components.first { it is JLabel && it.text.contains("paused") }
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
            val label = e.components.first { it.name == "mascot" }
            assertTrue("$h: shown", e.mascotShown)
            assertTrue("$h: label ${label.bounds} holds the icon ${e.mascotIcon!!.iconWidth}x${e.mascotIcon!!.iconHeight}", label.height >= e.mascotIcon!!.iconHeight && label.width >= e.mascotIcon!!.iconWidth && label.y >= 0)
        }
    }

    /** D-329: the mascot painted at the narrow size (64 px) is the whole mascot, scaled: its art reaches both the top and the bottom of its box, as at 88 px. */
    fun `test the mascot is painted whole at 64 and 88 px`() {
        for ((width, size) in listOf(420 to 64, 900 to 88)) {
            val e = EmptyState("The app is paused by Android in the background. Its objects come back when you open the app.", mascot = true)
            e.setSize(width, 600)
            e.dispatchEvent(java.awt.event.ComponentEvent(e, java.awt.event.ComponentEvent.COMPONENT_RESIZED))
            val icon = e.mascotIcon!!
            val box = com.intellij.util.ui.JBUI.scale(size)
            assertEquals("$width: the icon's own size", box, icon.iconWidth)
            val image = java.awt.image.BufferedImage(box, box, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            icon.paintIcon(e, g, 0, 0)
            g.dispose()
            var top = -1; var bottom = -1
            for (y in 0 until box) {
                val any = (0 until box).any { x -> (image.getRGB(x, y) ushr 24) > 40 }
                if (any) { if (top < 0) top = y; bottom = y }
            }
            assertTrue("$width: art reaches the top (first painted row $top of $box)", top in 0..box / 6)
            assertTrue("$width: art reaches the bottom (last painted row $bottom of $box)", bottom >= box - box / 6)
        }
    }

    /**
     * D-329: the panels set the mascot, the text and the hint of a pane that is laid out already (the card shows at 420 px with a size
     * it had before). A change must ask for a new layout, or the label keeps the size it had and clips the mascot at its top and bottom.
     */
    fun `test changing the mascot, the text or the hint of a laid out pane asks for a new layout`() {
        val e = EmptyState()
        e.setSize(420, 600)
        e.dispatchEvent(java.awt.event.ComponentEvent(e, java.awt.event.ComponentEvent.COMPONENT_RESIZED))
        var asked = e.layoutRequests
        e.mascot = true
        assertTrue("the mascot asks for a layout", e.layoutRequests > asked); asked = e.layoutRequests
        e.text = "The app is paused by Android in the background. Its objects come back when you open the app."
        assertTrue("the text asks for a layout", e.layoutRequests > asked); asked = e.layoutRequests
        e.hint = "Network history stays readable meanwhile."
        assertTrue("the hint asks for a layout", e.layoutRequests > asked)
        e.doLayout()
        val label = e.components.first { it.name == "mascot" }
        assertTrue("the mascot's label ${label.bounds} holds its icon ${e.mascotIcon!!.iconHeight}", label.height >= e.mascotIcon!!.iconHeight)
    }

    /** 420 px: the mascot is drawn whole at its full size: its bounds hold the whole icon inside the pane, and its art reaches both sides of its box when the pane is painted. */
    fun `test the mascot is drawn whole inside the pane at 420 px`() {
        val e = EmptyState("The app is paused by Android in the background. Its objects come back when you open the app.", mascot = true)
        e.hint = "Network history stays readable meanwhile."
        e.setSize(420, 600)
        e.dispatchEvent(java.awt.event.ComponentEvent(e, java.awt.event.ComponentEvent.COMPONENT_RESIZED))
        e.doLayout()
        val icon = e.mascotIcon!!
        val view = e.components.first { it.name == "mascot" }
        assertTrue("the mascot ${view.bounds} lies in the pane", java.awt.Rectangle(0, 0, 420, 600).contains(view.bounds))
        assertTrue("the mascot ${view.bounds} has the icon's full size ${icon.iconWidth}x${icon.iconHeight}", view.width >= icon.iconWidth && view.height >= icon.iconHeight)
        val image = java.awt.image.BufferedImage(420, 600, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics(); e.paint(g); g.dispose()
        val box = view.bounds
        val columns = (box.x until box.x + box.width).filter { x -> (box.y until box.y + box.height).any { y -> (image.getRGB(x, y) ushr 24) > 40 } }
        assertTrue("art reaches the left of the box ${box} (first ${columns.firstOrNull()})", columns.isNotEmpty() && columns.first() - box.x <= icon.iconWidth / 6)
        assertTrue("art reaches the right of the box ${box} (last ${columns.lastOrNull()})", columns.isNotEmpty() && box.x + box.width - 1 - columns.last() <= icon.iconWidth / 6)
    }

    /** Only a pane narrower than the image itself scales it, and then it still shows whole inside the pane. */
    fun `test the mascot scales only in a pane narrower than itself`() {
        val e = EmptyState("The app is paused.", mascot = true)
        e.setSize(40, 600)
        e.dispatchEvent(java.awt.event.ComponentEvent(e, java.awt.event.ComponentEvent.COMPONENT_RESIZED))
        e.doLayout()
        val view = e.components.first { it.name == "mascot" }
        assertTrue("the mascot ${view.bounds} lies in a 40 px pane", java.awt.Rectangle(0, 0, 40, 600).contains(view.bounds))
    }

    /** The 64 px mascot is the 96 px mascot scaled, not cropped: the box of its painted pixels is the 96 px box times 64/96, within 2 px on each side. */
    fun `test the 64 px mascot has the painted box of the 96 px one scaled`() {
        fun box(icon: javax.swing.Icon): IntArray {
            val n = icon.iconWidth
            val image = java.awt.image.BufferedImage(n, n, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics(); icon.paintIcon(null, g, 0, 0); g.dispose()
            var x0 = n; var y0 = n; var x1 = -1; var y1 = -1
            for (y in 0 until n) for (x in 0 until n) if ((image.getRGB(x, y) ushr 24) > 40) { x0 = minOf(x0, x); y0 = minOf(y0, y); x1 = maxOf(x1, x); y1 = maxOf(y1, y) }
            return intArrayOf(x0, y0, x1, y1)
        }
        // the loaded icon itself can report 1 px before its first paint (headless CI), and a scale by 1 returns it as is:
        // the reference is the art scaled to 144 px (1.5x), a copy that reports its size
        val big = com.intellij.util.IconUtil.scale(com.intellij.openapi.util.IconLoader.getIcon("/icons/mascot.svg", EmptyState::class.java.classLoader), null, 1.5f)
        assertEquals("the reference art's size", 144, big.iconWidth)
        val e = EmptyState("The app is paused.", mascot = true)
        e.setSize(420, 600)
        e.dispatchEvent(java.awt.event.ComponentEvent(e, java.awt.event.ComponentEvent.COMPONENT_RESIZED))
        val small = e.mascotIcon!!
        assertEquals(64, small.iconWidth)
        val b = box(big); val s = box(small)
        for (k in 0..3) {
            val want = Math.round(b[k] * 64f / 144f)
            assertTrue("edge $k: 144 px box ${b.toList()}, 64 px box ${s.toList()}", Math.abs(s[k] - want) <= 2)
        }
    }
}
