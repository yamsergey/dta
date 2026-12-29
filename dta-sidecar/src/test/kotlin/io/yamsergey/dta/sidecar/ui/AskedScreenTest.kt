package io.yamsergey.dta.sidecar.ui

import io.yamsergey.dta.sidecar.ui.data.DataScreen
import io.yamsergey.dta.sidecar.ui.kit.Opened
import io.yamsergey.dta.sidecar.ui.network.NetworkListModel
import io.yamsergey.dta.sidecar.ui.network.NetworkScreen
import io.yamsergey.dta.sidecar.ui.vm.ViewModelsScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A shortcut or a notification action opens its own screen from any state; a bottom-bar tap keeps what was open (FR-006). */
class AskedScreenTest {
    @Test
    fun `asked for, a section keeps its list and nothing that lay over it`() {
        val listing = NetworkListModel.Listing(NetworkListModel.State(), null, null, "")
        val top = atTop(NetworkScreen.Kept("status:5xx", emptySet(), emptyList(), 2, true, null, null, listing)) as NetworkScreen.Kept
        assertEquals("status:5xx", top.search)
        assertEquals(false, top.rules)
        assertNull(top.sheet)
        assertNull(top.entry)
        assertNull(atTop(DataScreen.Kept(null, "log")))
        assertNull(atTop(ViewModelsScreen.Kept(null, framework = true)))
        assertNull(atTop(null))
    }

    @Test
    fun `a new intent opens what it names that way and closes the sheets`() {
        val activity = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()
        val intent = activity.substringAfter("override fun onNewIntent").substringBefore("\n    }")
        assertTrue("show(it, asked = true)" in intent, intent)
        assertTrue("if (asked) atTop(it) else it" in activity)
        assertTrue("OpenDialogs.closeAll()" in intent, intent)
    }

    @Test
    fun `dialogs still open are closed, once`() {
        val closed = mutableListOf<String>()
        val open = mutableSetOf("a", "b")
        val dialogs = Opened<String>({ it in open }, { closed += it; open -= it })
        dialogs.add("a")
        dialogs.add("b")
        open -= "a"
        dialogs.closeAll()
        dialogs.closeAll()
        assertEquals(listOf("b"), closed)
    }
}
