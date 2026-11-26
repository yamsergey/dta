package io.yamsergey.dta.studio.ui

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.util.ui.UIUtil
import java.awt.Font

/** Feature 075 rule 3: the font the app's data is set in (names, cells, classes, paths), the editor's own, at the label size. */
fun monoFont(size: Int = UIUtil.getLabelFont().size, style: Int = Font.PLAIN): Font =
    UIUtil.getFontWithFallback(EditorColorsManager.getInstance().globalScheme.editorFontName, style, size)
