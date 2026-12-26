package io.yamsergey.dta.sidecar.ui.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A theme or window size change rebuilds the Network screen: the query, the chips, the selection and the open entry stay. */
class KeptStateTest {
    @Test
    fun `a new list takes the query and chips before its first read`() {
        val api = FakeNetworkApi(listOf(FakeNetworkApi.http(1)))
        val model = NetworkListModel(api)
        model.restore("places", setOf(NetworkListModel.Chip.HTTP))
        assertEquals(0, api.queries.size, "nothing is read until the screen is shown")
        model.refresh()
        assertEquals("kind:http places", api.queries.single().q)
        assertEquals(setOf(NetworkListModel.Chip.HTTP), model.state.chips)
    }

    @Test
    fun `the pages of the open detail are kept in order`() {
        val history = DetailHistory<String>()
        history.restore(listOf("message", "connection"))
        assertEquals("connection", history.current)
        assertEquals(listOf("message", "connection"), history.all)
        assertEquals("message", history.back())
    }

    private val activity = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()

    @Test
    fun `the activity hands the state on across a recreate and a size change`() {
        assertTrue("override fun onRetainNonConfigurationInstance()" in activity)
        assertTrue("lastNonConfigurationInstance as? NetworkScreen.Kept" in activity)
        val changed = activity.substringAfter("override fun onConfigurationChanged").substringBefore("\n    }")
        assertTrue("network?.keep()" in changed && "show(section, kept)" in changed, changed)
    }
}
