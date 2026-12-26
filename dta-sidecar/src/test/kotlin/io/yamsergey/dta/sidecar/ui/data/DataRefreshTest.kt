package io.yamsergey.dta.sidecar.ui.data

import java.io.File
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Data is read when opened and again on return (feature 081): what the app added is there without leaving the store. */
class DataRefreshTest {
    private val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/data/DataScreen.kt").readText()

    @Test
    fun `every open level reads again when the sidecar is shown`() {
        assertFalse(Regex("""level\(.*\) \{ \}""").containsMatchIn(screen), "a level with an empty reload keeps what it read first")
    }

    @Test
    fun `a table read again keeps the pages that were loaded`() {
        val api = FakeDataApi().also {
            it.schemas["db:weather.db"] = FakeDataApi.placesSchema()
            it.rows["db:weather.db"] = FakeDataApi.placesRows()
        }
        val table = TableModel(api, "db:weather.db", "saved_places", TimeZone.getTimeZone("UTC"), pageSize = 1)
        table.load()
        table.loadMore()
        table.load()
        assertEquals(2, table.state.rows.size)
    }
}
