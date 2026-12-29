package io.yamsergey.dta.studio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.JBSplitter
import io.yamsergey.dta.protocol.data.DiBinding
import io.yamsergey.dta.protocol.data.DiGraph
import io.yamsergey.dta.protocol.data.DiReport
import java.awt.Component
import java.awt.Container

/** The DI view's tree stays usable: a long binding title is cut, and the split stacks when both sides do not fit. */
class DiSplitTest : BasePlatformTestCase() {
    private val name = "extremelyLongAlertsSubscriptionRepositoryImplementationForTheWeatherFeature"

    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())
    private fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }

    private fun view(): DiView = DiView().also {
        javax.swing.SwingUtilities.updateComponentTreeUI(it)
        it.show(DiReport(listOf(DiGraph("hilt", "SingletonComponent", listOf(DiBinding("app.AlertsClient", name, kind = "singleton", id = "0.0"))))))
    }

    private fun size(v: DiView, w: Int, h: Int): JBSplitter {
        v.setSize(w, h)
        repeat(3) { layout(v); com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents() }
        return all(v).filterIsInstance<JBSplitter>().first()
    }

    fun `test at the width of a 900 px window the tree keeps a usable width and the mode switch is whole`() {
        val v = view()
        val split = size(v, 613, 240)
        assertFalse("side by side", split.orientation)
        assertTrue("tree ${split.firstComponent.width} px", split.firstComponent.width >= 200)
        val switch = all(v).first { it.javaClass.simpleName.contains("SegmentedButton") }
        val at = javax.swing.SwingUtilities.convertRectangle(switch.parent, switch.bounds, v)
        assertTrue("switch $at in ${v.width}", at.x >= split.secondComponent.x && at.x + at.width <= v.width && switch.width >= switch.preferredSize.width)
        assertTrue(v.header.text, name in v.header.text)
        assertTrue(v.header.toolTipText, name in v.header.toolTipText.substringBefore("app.AlertsClient"))
    }

    fun `test the split stacks when the tree and the detail do not fit side by side`() {
        val v = view()
        assertTrue(size(v, 420, 240).orientation)
        assertFalse(size(v, 900, 330).orientation)
    }
}
