package io.yamsergey.dta.studio.toolwindow

import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.studio.ui.ThemeFollow
import java.awt.Color
import javax.swing.UIManager

/**
 * D-309 (1, 2): after the theme is switched, the Network query line and the Runtime section combo take the new theme's colours.
 * A theme cannot be switched in a unit test (only one is installed), so the stale state is made by hand.
 */
class ThemeSwitchTest : BasePlatformTestCase() {
    fun testAnEditorThatKeptTheOldSchemeTakesTheGlobalOneAgain() {
        val document = com.intellij.openapi.editor.EditorFactory.getInstance().createDocument("run:all")
        val editor = com.intellij.openapi.editor.EditorFactory.getInstance().createEditor(document, project) as EditorEx
        try {
            val old = EditorColorsManager.getInstance().globalScheme.clone() as EditorColorsScheme
            old.setAttributes(HighlighterColors.TEXT, TextAttributes(Color(1, 2, 3), null, null, null, 0))
            editor.colorsScheme = old
            ThemeFollow.refresh(editor)
            val shown = editor.colorsScheme.getAttributes(HighlighterColors.TEXT).foregroundColor
            val wanted = EditorColorsManager.getInstance().globalScheme.getAttributes(HighlighterColors.TEXT).foregroundColor
            assertEquals(wanted, shown)
        } finally { com.intellij.openapi.editor.EditorFactory.getInstance().releaseEditor(editor) }
    }

    fun testTheRuntimeSectionComboReadsItsColoursWhenItPaints() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val panel = io.yamsergey.dta.studio.data.RuntimePanel(project, scope, ui = { it.run() }) { _, _ -> kotlinx.serialization.json.JsonObject(emptyMap()) }
        val box = panel.sectionBox
        @Suppress("UNCHECKED_CAST")
        val renderer = (box as javax.swing.JComboBox<Any>).renderer
        val key = "ComboBox.foreground"
        val before = UIManager.getColor(key)
        try {
            // the theme changed after the combo and its list were made
            UIManager.put(key, Color(11, 22, 33))
            val face = renderer.getListCellRendererComponent(javax.swing.JList(), box.getItemAt(0), -1, false, false)
            assertEquals(Color(11, 22, 33), face.foreground)
        } finally { UIManager.put(key, before); UIUtil.dispatchAllInvocationEvents() }
    }
}
