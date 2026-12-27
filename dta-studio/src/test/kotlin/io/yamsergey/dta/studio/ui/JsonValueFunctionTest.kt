package io.yamsergey.dta.studio.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** D-378: the Formatted viewer reads a function unquoted, by its marked place; an app string that reads the same stays a string. */
class JsonValueFunctionTest : BasePlatformTestCase() {
    fun `test a selected function reads unquoted and a string that reads the same does not`() {
        val view = JsonValueView(project)
        view.show("action", "\"→ function\"", structured = false, functions = listOf(emptyList()))
        assertEquals("→ function", view.shownText)
        view.show("arrowText", "\"→ function\"", structured = false)
        assertEquals("\"→ function\"", view.shownText)
        view.show("state", "{\n  \"onPick\": \"→ function\",\n  \"title\": \"→ function\"\n}", structured = true, functions = listOf(listOf("onPick")))
        assertEquals("{\n  \"onPick\": → function,\n  \"title\": \"→ function\"\n}", view.shownText)
        view.refresh("state", "{\n  \"onPick\": \"→ function\"\n}", functions = listOf(listOf("onPick")))
        assertEquals("{\n  \"onPick\": → function\n}", view.shownText)
    }

    /** Unquoted it is no JSON: the highlighter's mark of a wrong character is painted over, at the function only. */
    fun `test the editor does not mark a function as a wrong character`() {
        val view = JsonValueView(project)
        view.show("state", "{\n  \"title\": \"→ function\",\n  \"onPick\": \"→ function\"\n}", structured = true, functions = listOf(listOf("onPick")))
        view.addNotify()
        fun children(c: java.awt.Component): List<java.awt.Component> = if (c is java.awt.Container) c.components.flatMap { listOf(it) + children(it) } else emptyList()
        children(view).filterIsInstance<io.yamsergey.dta.studio.network.BodyEditor>().forEach { it.addNotify() }
        try {
            val editor = com.intellij.openapi.editor.EditorFactory.getInstance().allEditors.last() as com.intellij.openapi.editor.ex.EditorEx
            val text = editor.document.text
            val over = editor.markupModel.allHighlighters.filter { it.getTextAttributes(null)?.backgroundColor == editor.colorsScheme.defaultBackground }
            assertEquals(listOf(text.lastIndexOf("→ function")), over.map { it.startOffset })
            assertEquals("→ function", text.substring(over.single().startOffset, over.single().endOffset))
        } finally {
            children(view).filterIsInstance<io.yamsergey.dta.studio.network.BodyEditor>().forEach { it.removeNotify() }
            view.removeNotify()
        }
    }
}
