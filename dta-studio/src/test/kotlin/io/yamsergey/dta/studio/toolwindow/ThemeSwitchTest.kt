package io.yamsergey.dta.studio.toolwindow

import com.intellij.ide.ui.LafManager
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.DaemonSession
import io.yamsergey.dta.studio.network.NetworkController
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** D-309 (1, 2): after the theme is switched, the Network query line and the Runtime section combo take the new theme's colours. */
class ThemeSwitchTest : BasePlatformTestCase() {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)
    private val network = NetworkController(context, scope)

    override fun tearDown() {
        try { scope.cancel(); daemon.close() } finally { super.tearDown() }
    }

    /** Switches to the first installed theme whose darkness differs from the current one; returns a way back. */
    private fun switchTheme(): () -> Unit {
        val lm = LafManager.getInstance()
        val before = lm.currentUIThemeLookAndFeel
        val other = lm.installedThemes.firstOrNull { it.isDark != before.isDark } ?: error("no theme of the other kind installed")
        lm.setCurrentLookAndFeel(other, false)
        lm.updateUI()
        UIUtil.dispatchAllInvocationEvents()
        return { lm.setCurrentLookAndFeel(before, false); lm.updateUI(); UIUtil.dispatchAllInvocationEvents() }
    }

    fun testTheQueryLineTakesTheNewThemesTextColour() {
        val panel = NetworkPanel(project, network, context, scope)
        val editor = panel.queryField.getEditor(true) ?: error("no editor")
        val back = switchTheme()
        try {
            val shown = editor.colorsScheme.getAttributes(HighlighterColors.TEXT).foregroundColor
            val wanted = EditorColorsManager.getInstance().globalScheme.getAttributes(HighlighterColors.TEXT).foregroundColor
            assertEquals("the query text colour after a theme switch", wanted, shown)
        } finally { back() }
    }

    fun testTheRuntimeSectionComboTakesTheNewThemesColours() {
        val panel = io.yamsergey.dta.studio.data.RuntimePanel(project, scope, ui = { it.run() }) { _, _ -> kotlinx.serialization.json.JsonObject(emptyMap()) }
        val box = panel.sectionBox
        val back = switchTheme()
        try {
            @Suppress("UNCHECKED_CAST")
            val renderer = (box as javax.swing.JComboBox<Any>).renderer
            val face = renderer.getListCellRendererComponent(javax.swing.JList(), box.getItemAt(0), -1, false, false)
            assertEquals(UIUtil.getListForeground(false, true), face.foreground)
        } finally { back() }
    }
}
