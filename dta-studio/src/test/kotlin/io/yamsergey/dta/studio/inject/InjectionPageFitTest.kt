package io.yamsergey.dta.studio.inject

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Component
import java.awt.Container
import javax.swing.JCheckBox

/** The Settings dialog opens about 900 px wide: no switch's text is wider than the page has, so none is cut. */
class InjectionPageFitTest : BasePlatformTestCase() {
    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())

    fun testTheTimelineSwitchsTextTakesNoMoreRoomThanTheOthers() {
        val page = InjectionConfigurable()
        try {
            val switches = all(page.createComponent()!!).filterIsInstance<JCheckBox>()
            val timeline = switches.single { it.text.contains("Timeline: record") }
            val widest = switches.single { it.text.startsWith("WebView pages") }.preferredSize.width
            assertTrue("Timeline's switch is ${timeline.preferredSize.width} px, the WebView one $widest", timeline.preferredSize.width <= widest)
            assertTrue("its words stay", timeline.text.contains("taps, screens, network, ViewModel changes"))
        } finally { page.disposeUIResources() }
    }
}
