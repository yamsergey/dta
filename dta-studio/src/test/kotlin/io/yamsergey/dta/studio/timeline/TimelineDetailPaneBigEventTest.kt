package io.yamsergey.dta.studio.timeline

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.present.timeline.TimelineView
import io.yamsergey.dta.protocol.timeline.AppPayload
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import java.awt.Component
import java.awt.Container
import javax.swing.JLabel
import javax.swing.text.JTextComponent

/** PLUGIN-084: a ~200 KB data-write event (its change holds a 100 000-character value) still shows its detail. */
class TimelineDetailPaneBigEventTest : BasePlatformTestCase() {
    private fun texts(c: Component, out: MutableList<String>): MutableList<String> {
        if (c is JLabel && c.text != null) out += c.text
        if (c is JTextComponent && c.text != null) out += c.text
        if (c is Container) c.components.forEach { texts(it, out) }
        return out
    }

    fun testABigEventShowsItsDetailWithTheChangeRow() {
        val value = "plain words of a long note ".repeat(4000).take(100_000)
        val change = "qa_note_084_1 = $value (string)"
        val big = TimelineEvent("1:5", 5, 1, 1, "dta", "dta/data.write", title = "data write $change", app = AppPayload("data.write", mapOf("target" to "prefs:settings", "change" to change)))
        val pane = TimelineDetailPane(onSelect = {}, onOpenNetwork = {}, onOpenLayout = {}, onCopy = {}, openSource = { _, _, _ -> })
        val started = System.nanoTime()
        pane.show(TimelineTabState(view = TimelineView(events = listOf(big), selectedId = big.id)))
        val took = (System.nanoTime() - started) / 1_000_000
        pane.setSize(600, 800); pane.doLayout()
        val t = texts(pane, mutableListOf())
        assertTrue("change row shown: ${t.map { it.take(60) }}", t.any { it == "change:" })
        assertTrue("the change is shown whole", t.any { value in it })
        assertTrue("shown in $took ms", took < 5_000)
    }
}
