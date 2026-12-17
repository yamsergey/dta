package io.yamsergey.dta.studio.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.present.StatementKind
import io.yamsergey.dta.present.context.Banner
import io.yamsergey.dta.present.context.Connection
import io.yamsergey.dta.present.context.ContextState
import java.awt.Component
import java.awt.Container
import javax.swing.JLabel

/** Feature 075 (H2, H3): the banner says no DTA once, in one line when the window is narrow, never breaking a coordinate. */
class BannerPanelTest : BasePlatformTestCase() {
    private fun text(p: BannerPanel): String {
        fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())
        return all(p).filterIsInstance<JLabel>().joinToString(" ") { it.text.orEmpty() }
    }

    private val long = Banner(StatementKind.DEGRADED, "app has no DTA inside. Add io.github.yamsergey:dta-sidekick to debugImplementation.", short = "This app has no DTA: add it to the debug build.")

    fun `test a wide window shows the whole statement`() {
        val p = BannerPanel().apply { show(long); setSize(900, 40); doLayout() }
        assertTrue(text(p), text(p).contains("Add"))
        assertFalse(text(p), text(p).contains("This app has no DTA"))
    }

    fun `test a narrow window shows the one-line statement`() {
        val p = BannerPanel().apply { show(long); setSize(420, 40); doLayout() }
        assertTrue(text(p), text(p).contains("This app has no DTA: add it to the debug build."))
    }

    fun `test the library coordinate does not break across lines`() {
        val p = BannerPanel().apply { show(long); setSize(900, 40); doLayout() }
        assertTrue(text(p), text(p).contains("<nobr>io.github.yamsergey:dta-sidekick</nobr>"))
    }

    fun `test the app without DTA has a short statement, the others none`() {
        val none = ContextState(device = "emulator-5554", app = "io.example", connection = Connection.NO_DTA, daemon = io.yamsergey.dta.present.context.DaemonInfo(io.yamsergey.dta.present.context.DaemonPhase.CONNECTED))
        assertEquals("This app has no DTA: add it to the debug build.", none.banner?.short)
        assertNull(none.copy(connection = Connection.LOST).banner?.short)
    }
}
