package io.yamsergey.dta.sidecar.ui

import io.yamsergey.dta.protocol.data.StoreKind
import io.yamsergey.dta.protocol.data.StoreList
import io.yamsergey.dta.sidecar.ui.data.DataListModel
import io.yamsergey.dta.sidecar.ui.data.FakeDataApi
import io.yamsergey.dta.sidecar.ui.network.FakeNetworkApi
import io.yamsergey.dta.sidecar.ui.network.NetworkListModel
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the computer adds (FR-073): the real install command, in Settings and on the sections' empty states. */
class ComputerLineTest {
    private val strings = File(System.getProperty("dta.sidecar.res"), "values/strings.xml").readText()

    @Test
    fun `the command installs the CLI from its tap`() {
        assertEquals("brew install yamsergey/packages/dta-cli", ComputerLine.CLI_INSTALL)
    }

    @Test
    fun `the line says what the computer adds and how to get it`() {
        val line = Regex("""<string name="dta_sidecar_computer_line">([^<]*)</string>""").find(strings)!!.groupValues[1]
        assertEquals("On your computer: also Timeline, the heap and your own scripts. Android Studio plugin · ${ComputerLine.CLI_INSTALL}", line)
    }

    @Test
    fun `no requests yet is an empty state, a search that finds nothing or a failure is not`() {
        val model = NetworkListModel(FakeNetworkApi(emptyList()))
        assertFalse(model.state.noRequestsYet, "not read yet")
        model.refresh()
        assertTrue(model.state.noRequestsYet)
        model.setSearch("zzz")
        assertFalse(model.state.noRequestsYet)
        assertFalse(NetworkListModel.State(loaded = true, error = "Couldn't read the list: no").noRequestsYet)
        val full = NetworkListModel(FakeNetworkApi(listOf(FakeNetworkApi.http(1)))).also { it.refresh() }
        assertFalse(full.state.noRequestsYet)
    }

    @Test
    fun `an app with no store at all is an empty state`() {
        val api = FakeDataApi()
        val none = DataListModel(api, "Weather").also { it.load() }
        assertTrue(none.state.noStores)
        api.stores = StoreList(listOf(FakeDataApi.store(StoreKind.PREFS, "p", "plain")))
        none.load()
        assertFalse(none.state.noStores)
        api.stores = StoreList(emptyList())
        api.failure = IllegalStateException("no")
        assertFalse(DataListModel(api, "Weather").also { it.load() }.state.noStores, "a failed read is not an app without data")
    }
}
