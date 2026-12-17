package io.yamsergey.dta.studio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBList
import io.yamsergey.dta.protocol.data.DiBinding
import io.yamsergey.dta.protocol.data.DiGraph
import io.yamsergey.dta.protocol.data.DiReport
import java.awt.Component
import java.awt.Container

/** D-104: why a list of links is empty is read whole at any width of its pane (cut at both ends in the 420 px tab, robot IDE 2026-12-17). */
class DiEmptyTextTest : BasePlatformTestCase() {
    private companion object {
        const val NOTE = "Used by / depends on: only links seen in created instances' fields; factory definitions (ViewModels) have no instance to read, and definitions not created yet are not seen."
    }

    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())
    private fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }

    fun `test the reason of an empty list fits its pane after the tab is narrowed and widened`() {
        val v = DiView()
        v.show(DiReport(listOf(DiGraph("koin", "Koin", listOf(DiBinding("app.TradingRepository", "TradingRepository", kind = "factory", id = "0.0")), note = NOTE))))
        for (width in listOf(800, 380, 800)) {
            v.setSize(width, 600)
            layout(v); layout(v)
            val lists = all(v).filterIsInstance<JBList<*>>()
            assertEquals(2, lists.size)
            lists.forEach { l ->
                val text = l.emptyText
                assertTrue("$width px: the text is ${text.preferredSize.width} px wide in a pane of ${l.parent.width}", l.parent.width > 0 && text.preferredSize.width <= l.parent.width)
                assertTrue(text.toString(), text.toString().replace(Regex("\\s+"), " ").contains("not created yet are not seen"))
            }
        }
    }
}
