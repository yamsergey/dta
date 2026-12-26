package io.yamsergey.dta.sidecar.ui.data

import io.yamsergey.dta.protocol.data.PrefEntry
import io.yamsergey.dta.protocol.data.PrefType
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Data is read when opened and again on return (feature 081): what the app added is there without leaving the store. */
class DataRefreshTest {
    private val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/data/DataScreen.kt").readText()

    @Test
    fun `every open level reads again when the sidecar is shown`() {
        assertFalse(Regex("""level\(.*\) \{ \}""").containsMatchIn(screen), "a level with an empty reload keeps what it read first")
    }

    private val store = "datastore:settings.preferences_pb"

    @Test
    fun `a key is read again when its edit sheet opens, so an outside change is what it offers`() {
        val api = FakeDataApi().also { it.prefs[store] = listOf(PrefEntry("units", PrefType.STRING, JsonPrimitive("metric"))) }
        val keys = KeyValueModel(api, store, "Weather").apply { load() }
        api.prefs[store] = listOf(PrefEntry("units", PrefType.STRING, JsonPrimitive("imperial"))) // the CLI changes it
        assertEquals("imperial", keys.fresh("units")?.editText)
        assertEquals("imperial", keys.state.rows.single().editText, "the screen shows it too")
        api.prefs[store] = emptyList()
        assertNull(keys.fresh("units"), "a key removed outside opens nothing")
        api.failure = IllegalStateException("gone")
        assertNull(keys.fresh("units"))
    }

    @Test
    fun `a table row is read again by its key when it is opened`() {
        val api = FakeDataApi().also {
            it.schemas["db:weather.db"] = FakeDataApi.placesSchema()
            it.rows["db:weather.db"] = FakeDataApi.placesRows()
        }
        val table = TableModel(api, "db:weather.db", "saved_places", "Weather", TimeZone.getTimeZone("UTC")).apply { load() }
        val oslo = table.state.rows.first()
        val page = api.rows.getValue("db:weather.db")
        api.rows["db:weather.db"] = page.copy(rows = page.rows.map { r -> if (r[0].value == "oslo") listOf(r[0], FakeDataApi.text("Christiania")) + r.drop(2) else r }.reversed())
        assertEquals("Christiania", table.fresh(oslo)?.cells?.get(1)?.text)
    }

    @Test
    fun `the sheets open from what was just read`() {
        val dir = "src/main/kotlin/io/yamsergey/dta/sidecar/ui/data/"
        assertTrue("model.fresh(" in File(dir + "KeyValueScreen.kt").readText())
        assertTrue("model.fresh(" in File(dir + "TableScreen.kt").readText())
    }

    @Test
    fun `a table read again keeps the pages that were loaded`() {
        val api = FakeDataApi().also {
            it.schemas["db:weather.db"] = FakeDataApi.placesSchema()
            it.rows["db:weather.db"] = FakeDataApi.placesRows()
        }
        val table = TableModel(api, "db:weather.db", "saved_places", "Weather", TimeZone.getTimeZone("UTC"), pageSize = 1)
        table.load()
        table.loadMore()
        table.load()
        assertEquals(2, table.state.rows.size)
    }
}
