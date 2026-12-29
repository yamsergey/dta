package io.yamsergey.dta.sidecar.ui.data

import io.yamsergey.dta.protocol.data.PrefEntry
import io.yamsergey.dta.protocol.data.PrefType
import io.yamsergey.dta.protocol.data.StoreKind
import io.yamsergey.dta.protocol.data.StoreList
import io.yamsergey.dta.sidecar.ui.data.FakeDataApi.Companion.store
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * D-400: while the app is paused or not running its status is said again every few seconds and each time the Data screens
 * built their rows anew. A read that says the same leaves them alone.
 */
class DataRedrawTest {
    private val api = FakeDataApi(true).also {
        it.stores = StoreList(listOf(store(StoreKind.DATABASE, "weather.db", "room", entries = 4, size = 4096), store(StoreKind.PREFS, "p", "plain", entries = 1)))
        it.prefs["prefs:p"] = listOf(PrefEntry("units", PrefType.STRING, JsonPrimitive("metric")))
    }

    @Test
    fun `reading the stores and the keys again that say the same changes nothing on screen`() {
        val list = DataListModel(api, "Weather")
        list.load()
        val first = list.state.shape
        list.load()
        assertEquals(first, list.state.shape)

        val keys = KeyValueModel(api, "prefs:p", "Weather")
        keys.load()
        val read = keys.state.shape
        keys.load()
        assertEquals(read, keys.state.shape)

        api.prefs["prefs:p"] = listOf(PrefEntry("units", PrefType.STRING, JsonPrimitive("imperial")))
        keys.load()
        assertNotEquals(read, keys.state.shape, "another value is another screen")
    }

    /** The Android views have no JVM harness: that each screen builds its rows through it is read from the sources. */
    @Test
    fun `the four Data screens build their rows only when what they say changed`() {
        for (screen in listOf("DataScreen", "KeyValueScreen", "TablesScreen", "TableScreen")) {
            val source = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/data/$screen.kt").readText()
            assertTrue("redraw.of(" in source && ".shape" in source && "layOutNow()" in source, screen)
        }
    }
}
