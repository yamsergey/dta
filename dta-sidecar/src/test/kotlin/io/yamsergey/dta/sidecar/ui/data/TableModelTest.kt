package io.yamsergey.dta.sidecar.ui.data

import io.yamsergey.dta.protocol.data.Cell
import io.yamsergey.dta.protocol.data.CellType
import io.yamsergey.dta.protocol.data.QueryPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.yamsergey.dta.sidecar.ui.data.FakeDataApi.Companion.int
import io.yamsergey.dta.sidecar.ui.data.FakeDataApi.Companion.text
import java.util.TimeZone

/** A database on the phone (feature 081, US4): tables from the schema, rows by pages, dates for milliseconds, edit and delete through `data_db_exec`. */
class TableModelTest {
    private val utc = TimeZone.getTimeZone("UTC")

    private fun api(recorded: Boolean = false) = FakeDataApi(recorded).also {
        it.schemas["db:weather.db"] = FakeDataApi.placesSchema()
        it.rows["db:weather.db"] = FakeDataApi.placesRows()
    }

    @Test
    fun `the tables of a database with their row counts`() {
        val m = TablesModel(api(), "db:weather.db", "Weather"); m.load()
        assertEquals(listOf("forecast_cache", "log", "saved_places"), m.state.tables.map { it.name }, "tables only, by name")
        assertEquals(listOf("1 row", "0 rows", "2 rows"), m.state.tables.map { it.subtitle })
    }

    @Test
    fun `the tables of an app that is not running say why nothing changes`() {
        val a = api()
        val live = TablesModel(a, "db:weather.db", "Weather").also { it.load() }
        assertEquals(null, live.state.note)
        a.recorded = true
        live.load()
        assertEquals(recordedWhy("Weather", paused = false), live.state.note)
        a.paused = true
        live.load()
        assertEquals(recordedWhy("Weather", paused = true), live.state.note)
    }

    @Test
    fun `a page of rows asks for the table by its quoted name`() {
        val a = api()
        val t = TableModel(a, "db:weather.db", "saved_places", "Weather", utc, pageSize = 1); t.load()
        assertEquals("SELECT * FROM \"saved_places\" LIMIT 1 OFFSET 0", a.queries.single().second)
        assertEquals(1, t.state.rows.size)
        assertEquals(2, t.state.total)
        assertTrue(t.state.hasMore)
        t.loadMore()
        assertEquals("SELECT * FROM \"saved_places\" LIMIT 1 OFFSET 1", a.queries.last().second)
        assertEquals(2, t.state.rows.size)
        assertFalse(t.state.hasMore)
        assertEquals("2 rows", t.state.count)
    }

    @Test
    fun `a quote in a table name is doubled`() {
        val a = api()
        a.schemas["db:weather.db"] = a.schemas.getValue("db:weather.db").copy(objects = listOf(io.yamsergey.dta.protocol.data.DbObject("we\"ird", "table", columns = listOf(io.yamsergey.dta.protocol.data.DbColumn("a", "TEXT")))))
        a.rows["db:weather.db"] = QueryPage("db:weather.db", listOf("a"), emptyList(), 0, 0)
        TableModel(a, "db:weather.db", "we\"ird", "Weather", utc).load()
        assertEquals("SELECT * FROM \"we\"\"ird\" LIMIT 50 OFFSET 0", a.queries.single().second)
    }

    @Test
    fun `milliseconds are also shown as dates and nulls say null`() {
        val t = TableModel(api(), "db:weather.db", "saved_places", "Weather", utc); t.load()
        val first = t.state.rows[0]
        assertEquals(listOf("id", "name", "country", "position", "addedAt"), first.cells.map { it.column })
        assertEquals("1766580062113", first.cells[4].text)
        assertEquals("2025-12-24 12:41", first.cells[4].date)
        assertNull(first.cells[3].date, "small numbers are not times")
        assertEquals("null", t.state.rows[1].cells[2].text)
        assertTrue(t.state.rows[1].cells[2].isNull)
    }

    @Test
    fun `long text and json open formatted`() {
        val a = api()
        a.schemas["db:weather.db"] = FakeDataApi.placesSchema()
        a.rows["db:weather.db"] = QueryPage("db:weather.db", listOf("place", "json"), listOf(listOf(text("oslo"), text("""{"a":1,"b":[1,2]}""")), listOf(text("x"), text("y".repeat(300)))), 0, 2)
        val t = TableModel(a, "db:weather.db", "forecast_cache", "Weather", utc); t.load()
        assertTrue(t.state.rows[0].cells[1].json)
        assertFalse(t.state.rows[0].cells[0].json)
        assertTrue(t.state.rows[1].cells[1].long, "300 characters open on their own")
    }

    @Test
    fun `cards on a phone and columns when there is room`() {
        assertEquals(false, TableModel.asColumns(widthDp = 411))
        assertEquals(true, TableModel.asColumns(widthDp = 673))
    }

    @Test
    fun `editing a cell updates the row by its primary key with the new value typed like the old`() {
        val a = api()
        val t = TableModel(a, "db:weather.db", "saved_places", "Weather", utc); t.load()
        t.edit(t.state.rows[0], "name", "Oslo 2")
        assertEquals("db:weather.db" to "UPDATE \"saved_places\" SET \"name\" = 'Oslo 2' WHERE \"id\" = 'oslo'", a.execs.single())
        t.edit(t.state.rows[0], "position", "7")
        assertEquals("UPDATE \"saved_places\" SET \"position\" = 7 WHERE \"id\" = 'oslo'", a.execs.last().second)
        assertEquals(3, a.queries.size, "the page is read again after each change")
    }

    @Test
    fun `a text with a quote is escaped and null can be set`() {
        val a = api()
        val t = TableModel(a, "db:weather.db", "saved_places", "Weather", utc); t.load()
        t.edit(t.state.rows[0], "name", "O'Slo")
        assertEquals("UPDATE \"saved_places\" SET \"name\" = 'O''Slo' WHERE \"id\" = 'oslo'", a.execs.last().second)
        t.edit(t.state.rows[0], "country", null)
        assertEquals("UPDATE \"saved_places\" SET \"country\" = NULL WHERE \"id\" = 'oslo'", a.execs.last().second)
    }

    @Test
    fun `a number that is not one is refused and nothing is sent`() {
        val a = api()
        val t = TableModel(a, "db:weather.db", "saved_places", "Weather", utc); t.load()
        val e = assertFailsWith<IllegalArgumentException> { t.edit(t.state.rows[0], "position", "x") }
        assertTrue(e.message!!.contains("position"), e.message)
        assertTrue(a.execs.isEmpty())
    }

    @Test
    fun `deleting a row removes it by its primary key`() {
        val a = api()
        val t = TableModel(a, "db:weather.db", "saved_places", "Weather", utc); t.load()
        t.delete(t.state.rows[1])
        assertEquals("DELETE FROM \"saved_places\" WHERE \"id\" = 'lisbon'", a.execs.single().second)
    }

    @Test
    fun `a table without a primary key can be read but not changed, and says why`() {
        val a = api()
        a.schemas["db:weather.db"] = FakeDataApi.placesSchema()
        a.rows["db:weather.db"] = QueryPage("db:weather.db", listOf("line"), listOf(listOf(text("a"))), 0, 1)
        val t = TableModel(a, "db:weather.db", "log", "Weather", utc); t.load()
        assertEquals("The table has no primary key: rows cannot be told apart, so they cannot be changed here.", t.state.readOnlyReason)
        assertFailsWith<IllegalStateException> { t.delete(t.state.rows[0]) }
        assertTrue(a.execs.isEmpty())
    }

    @Test
    fun `from files nothing can change and the reason is the app is not running`() {
        val a = api(recorded = true)
        val t = TableModel(a, "db:weather.db", "saved_places", "Weather", utc); t.load()
        assertEquals("Weather isn't running: shown from its files, changes need the app running.", t.state.readOnlyReason)
        assertFailsWith<IllegalStateException> { t.edit(t.state.rows[0], "name", "x") }
        assertFailsWith<IllegalStateException> { t.delete(t.state.rows[0]) }
        assertTrue(a.execs.isEmpty())
    }

    @Test
    fun `a blob says its size and a failure is stated`() {
        val a = api()
        a.rows["db:weather.db"] = QueryPage("db:weather.db", listOf("id"), listOf(listOf(Cell(CellType.BLOB, "0a0b", size = 2000, truncated = true))), 0, 1)
        val t = TableModel(a, "db:weather.db", "saved_places", "Weather", utc); t.load()
        assertEquals("blob 2000 B (first bytes 0a0b)", t.state.rows[0].cells[0].text)
        a.failure = IllegalStateException("database is locked")
        t.load()
        assertTrue(t.state.error!!.contains("database is locked"), t.state.error)
        assertNotNull(t.state.rows.firstOrNull(), "what was shown stays")
    }
}
