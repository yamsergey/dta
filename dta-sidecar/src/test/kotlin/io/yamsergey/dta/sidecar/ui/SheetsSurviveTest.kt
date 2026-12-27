package io.yamsergey.dta.sidecar.ui

import android.view.WindowManager.LayoutParams
import io.yamsergey.dta.sidecar.ui.kit.Opened
import io.yamsergey.dta.sidecar.ui.kit.restoredSoftInput
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * SIDECAR-017: day and night, and a new size, build the screens again. Every sheet and question of the sidecar is listed here
 * with what opens it again: a new one fails this test until it is listed, so none can be forgotten.
 */
class SheetsSurviveTest {
    private val main = File("src/main/kotlin/io/yamsergey/dta/sidecar")

    /** A dialog made in a file: how many, and the source lines that bring them back. */
    private class Sheet(val made: Int, val again: List<Pair<String, String>>)

    private val sheets = mapOf(
        "ui/json/NodeSheet.kt" to Sheet(1, listOf("ui/json/NodeSheet.kt" to "dialog.again = {")),
        "ui/layout/NodeDetailsSheet.kt" to Sheet(1, listOf("ui/layout/NodeDetailsSheet.kt" to "dialog.again = {")),
        "ui/network/ShareSheet.kt" to Sheet(1, listOf("ui/network/ShareSheet.kt" to "dialog.again = {")),
        "ui/rules/AddRuleSheet.kt" to Sheet(1, listOf("ui/network/NetworkScreen.kt" to "restore?.sheet?.let { showAddRule(")),
        "ui/rules/RulesScreen.kt" to Sheet(1, listOf("ui/network/NetworkScreen.kt" to "rulesScreen?.ask(it)")),
        "ui/data/RowSheet.kt" to Sheet(2, listOf("ui/data/TableScreen.kt" to "fun reopen(kept: RowSheet.Kept)", "ui/data/RowSheet.kt" to "if (kept?.asking == true) confirm(")),
        "ui/data/EditValueSheet.kt" to Sheet(1, listOf(
            "ui/data/RowSheet.kt" to "edits[it]?.invoke(kept.typed", "ui/data/KeyValueScreen.kt" to "fun reopen(", "ui/vm/StateScreen.kt" to "kept.edit?.let {")),
    )

    private val sources = main.walk().filter { it.extension == "kt" }.associate { it.relativeTo(main).invariantSeparatorsPath to it.readText() }

    @Test
    fun `every sheet and question is listed with what opens it again`() {
        assertTrue(sources.size > 20, "the sources are read: ${main.absolutePath}")
        val made = sources.filterKeys { it != "ui/kit/SheetDialog.kt" }
            .mapValues { (_, text) -> Regex("""\b(SheetDialog\(|AlertDialog\.Builder\(|(?<![A-Za-z])Dialog\(context)""").findAll(text).count() }.filterValues { it > 0 }
        assertEquals(sheets.mapValues { it.value.made }.toSortedMap(), made.toSortedMap())
        sheets.values.flatMap { it.again }.forEach { (file, line) -> assertTrue(line in sources.getValue(file), "$file: $line") }
    }

    @Test
    fun `nothing else opens a window over the screen`() {
        val others = Regex("""\b(PopupMenu|PopupWindow|ListPopupWindow|Spinner|DatePickerDialog|TimePickerDialog|DialogFragment)\(""")
        assertEquals(emptyList(), sources.filterValues { others.containsMatchIn(it) }.keys.toList())
    }

    @Test
    fun `the screen built again takes the sheets that open themselves, and the old one closes them`() {
        val open = mutableSetOf("node", "row", "share")
        val closed = mutableListOf<String>()
        val dialogs = Opened<String>({ it in open }, { closed += it; open -= it })
        listOf("node", "row", "share").forEach(dialogs::add)
        open -= "share" // dismissed by the person
        assertEquals(listOf("again node"), dialogs.take { if (it == "row") null else "again $it" })
        assertEquals(listOf("node"), closed)
        dialogs.closeAll()
        assertEquals(listOf("node", "row"), closed, "the row's sheet is its screen's: still tracked")
        val activity = sources.getValue("ui/MainActivity.kt")
        val changed = activity.substringAfter("fun onConfigurationChanged(").substringBefore("\n    }")
        assertTrue("OpenDialogs.stash()" in changed && "openAgain(kept)" in changed, changed)
        assertTrue("OpenDialogs.stash()" in activity.substringAfter("fun onRetainNonConfigurationInstance(").substringBefore("\n    }"))
    }

    @Test
    fun `a restored sheet's keyboard is as it was, shown or put away`() {
        val resize = LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        assertEquals(resize or LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE, restoredSoftInput(shown = true))
        assertEquals(resize or LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN, restoredSoftInput(shown = false))
        // Both sheets with a field keep whether the keyboard was on the screen, and give it to the one place that restores.
        val edit = sources.getValue("ui/data/EditValueSheet.kt")
        assertTrue("Typed(it.text.toString(), it.hasFocus(), dialog?.keyboardShown == true)" in edit)
        assertTrue("dialog.keyboardFor(input, restore.keyboard)" in edit)
        // A sheet just opened is for typing: its field has the focus and the keyboard.
        assertTrue("if (restore == null) dialog.keyboardFor(input, true)" in edit)
        val rule = sources.getValue("ui/rules/AddRuleSheet.kt")
        assertTrue("Kept(model, from, customOpen, problem.text.toString(), typing, dialog.keyboardShown)" in rule)
        assertTrue("dialog.keyboardFor(it, keyboard)" in rule)
        assertTrue("if (shown) field.post" in sources.getValue("ui/kit/SheetDialog.kt"))
    }
}
