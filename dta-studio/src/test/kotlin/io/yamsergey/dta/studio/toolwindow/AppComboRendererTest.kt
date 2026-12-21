package io.yamsergey.dta.studio.toolwindow

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.studio.ui.FitLabel
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel

/** 079 D4: in a narrow bar the app combo keeps `paused` whole at the right and shortens the package in the middle. */
class AppComboRendererTest : BasePlatformTestCase() {
    private val packages = listOf(
        "io.yamsergey.dta.fixture.channel", "io.yamsergey.dta.fixture.plain", "io.yamsergey.dta.apps.weather.hilt",
        "io.yamsergey.dta.apps.weather.metro", "io.yamsergey.dta.apps.broker.koin",
    )

    private fun cell(pkg: String, mark: String?, width: Int): JPanel {
        val renderer = AppComboRenderer { if (it == pkg) mark else null }
        val c = renderer.getListCellRendererComponent(JList<String>(), pkg, -1, false, false) as JPanel
        c.setSize(width, 24); c.doLayout()
        c.components.forEach { (it as? JPanel)?.doLayout() }
        // The fit label refits as it is given its bounds.
        return c
    }

    fun `test paused stays whole at the right, the package shortens in the middle, at 150 and 220 px`() {
        for (pkg in packages) for (w in listOf(150, 220)) {
            val c = cell(pkg, "paused", w)
            val name = c.components.filterIsInstance<FitLabel>().single()
            val mark = c.components.filterIsInstance<JLabel>().first { it !is FitLabel }
            assertEquals("$pkg $w", "paused", mark.text)
            assertTrue("$pkg $w: mark inside ${mark.bounds}", mark.x >= 0 && mark.x + mark.width <= w && mark.width >= mark.preferredSize.width)
            assertTrue("$pkg $w: name left of the mark ${name.bounds} ${mark.bounds}", name.x + name.width <= mark.x)
            assertTrue("$pkg $w: shortened, in the middle, ends like the package: ${name.text}", name.text == pkg || (name.text.contains("…") && name.text.endsWith(pkg.takeLast(3)) && name.text.startsWith("io")))
            assertEquals(pkg, name.toolTipText)
        }
    }

    fun `test an app that runs shows no mark and the whole name when it fits`() {
        val c = cell("io.yamsergey.dta.fixture.plain", null, 400)
        val name = c.components.filterIsInstance<FitLabel>().single()
        assertEquals("io.yamsergey.dta.fixture.plain", name.text)
        assertTrue(c.components.filterIsInstance<JLabel>().filter { it !is FitLabel }.all { it.text.isEmpty() || !it.isVisible })
    }
}
