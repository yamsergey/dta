package io.yamsergey.dta.sidecar.ui.rules

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A tap on a choice redraws the sheet while a text field has the focus. Removing that field made the platform look for the next
 * focus in a half removed tree ("parameter must be a descendant of this view"): the sheet holds the focus while it redraws.
 */
class SheetRedrawTest {
    private val sheet = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/rules/AddRuleSheet.kt").readText()
    private val render = sheet.substringAfter("private fun render()").substringBefore("column.removeAllViews()")

    @Test
    fun `the focus leaves the fields before they are removed`() {
        assertTrue("column.isFocusableInTouchMode = true" in sheet)
        assertTrue("if (column.hasFocus()) column.requestFocus()" in render, render)
    }

    @Test
    fun `leaving the address field that way does not redraw inside the redraw, and keeps what was typed`() {
        assertTrue("f.onFocusChangeListener = null" in render && "takeAddress()" in render, render)
    }

    @Test
    fun `the scopes appear while the address is typed, before anything can be turned on`() {
        val watcher = sheet.substringAfter("addressField = this").substringBefore("}, ui.matchWidth())")
        assertTrue("addTextChangedListener" in watcher && "renderScopes(" in watcher, watcher)
        assertTrue("problem." in watcher, "what asked for the address goes away once it is typed")
    }

    /** A tap on a chip redraws the sheet: the address being typed keeps the focus, so Enter still turns the rule on. */
    @Test
    fun `the address field gets the focus back after a redraw`() {
        assertTrue("val typing = addressField?.takeIf { it.hasFocus() }?.let { it.selectionStart to it.selectionEnd }" in render, render)
        val after = sheet.substringAfter("private fun render()").substringBefore("/** What the rule does and for how long")
        assertTrue("requestFocus()" in after.substringAfter("renderChoices(choices, scopes)\n        if (typing"), after)
        assertTrue("setSelection(" in after.substringAfter("if (typing"), after)
    }

    @Test
    fun `the Custom chip, which opens a field of its own, lets the address go first`() {
        assertTrue("ui.choice(\"Custom…\", customOpen) { this.column.requestFocus(); customOpen = true; render() }" in sheet)
    }
}
