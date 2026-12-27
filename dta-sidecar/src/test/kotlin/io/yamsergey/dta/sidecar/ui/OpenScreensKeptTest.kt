package io.yamsergey.dta.sidecar.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** A theme or window size change keeps what is open: a store and its table, a ViewModel's state, the Rules screen. */
class OpenScreensKeptTest {
    private fun read(path: String) = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/$path").readText()
    private val activity = read("MainActivity.kt")
    private val data = read("data/DataScreen.kt")
    private val viewModels = read("vm/ViewModelsScreen.kt")
    private val network = read("network/NetworkScreen.kt")

    @Test
    fun `the activity keeps whichever section's screen is there`() {
        assertTrue("private fun keep(): Any? = network?.keep() ?: data?.keep() ?: viewModels?.keep() ?: layout?.keep()" in activity)
        assertTrue("override fun onRetainNonConfigurationInstance(): Any? = Retained(keep(), networkList).also" in activity)
        val changed = activity.substringAfter("override fun onConfigurationChanged").substringBefore("\n    }")
        assertTrue(changed.indexOf("val kept = keep()") in 0 until changed.indexOf("data = null") && "show(section, kept)" in changed, changed)
        assertTrue("carried as? DataScreen.Kept" in activity.replace("io.yamsergey.dta.sidecar.ui.data.", ""))
        assertTrue("carried as? ViewModelsScreen.Kept" in activity.replace("io.yamsergey.dta.sidecar.ui.vm.", ""))
    }

    @Test
    fun `Data opens the store and the table it had, and reads the list on the way back to it`() {
        assertTrue("class Kept(val store: DataListModel.StoreRow?, val table: String?, val sheet: Any? = null)" in data)
        assertTrue("restore?.store?.let" in data && "openTable(it.id, table)" in data)
        assertTrue("if (!model.state.loaded) loadRoot()" in data.substringAfter("fun onBack()").substringBefore("\n    }"))
    }

    @Test
    fun `ViewModels opens the state it had, with the framework's folded or not`() {
        assertTrue("class Kept(val open: ViewModelListModel.Item?, val framework: Boolean, val state: StateScreen.Kept? = null)" in viewModels)
        assertTrue("restore?.open?.let { open(it, restore.state) }" in viewModels && "model.toggleFramework()" in viewModels)
    }

    /** SIDECAR-017: day and night, and a new size, build the screens again; the sheet that was open is opened there, with what was typed. */
    @Test
    fun `the sheet that is open over Data or a ViewModel is kept and taken off the old screen`() {
        val changed = activity.substringAfter("fun onConfigurationChanged(").substringBefore("\n    }")
        assertTrue(changed.indexOf("val kept = keep()") in 0 until changed.indexOf("data?.closeSheets()") && "viewModels?.closeSheets()" in changed, changed)
        assertTrue("open.current?.keep?.invoke()" in data && "open.current?.reopen?.invoke(sheet)" in data)
        assertTrue("open.current?.keep()" in viewModels && "open.current?.closeSheets()" in viewModels)
    }

    @Test
    fun `a recreate does not open Rules again because of the intent that once asked for it`() {
        assertTrue("""if (savedInstanceState == null && intent?.getStringExtra(EXTRA_SCREEN) == "rules")""" in activity)
    }

    @Test
    fun `the Rules screen is opened again`() {
        assertTrue("rulesScreen != null" in network.substringAfter("fun keep()").substringBefore("\n"))
        assertTrue("if (restore?.rules == true) openRules()" in network)
    }
}
