package io.yamsergey.dta.sidecar.ui.data

import io.yamsergey.dta.protocol.data.Access
import io.yamsergey.dta.protocol.data.Cell
import io.yamsergey.dta.protocol.data.CellType
import io.yamsergey.dta.protocol.data.DataWriteResult
import io.yamsergey.dta.protocol.data.DbColumn
import io.yamsergey.dta.protocol.data.DbObject
import io.yamsergey.dta.protocol.data.DbSchema
import io.yamsergey.dta.protocol.data.ExecResult
import io.yamsergey.dta.protocol.data.PrefEntry
import io.yamsergey.dta.protocol.data.PrefType
import io.yamsergey.dta.protocol.data.PrefsContent
import io.yamsergey.dta.protocol.data.QueryPage
import io.yamsergey.dta.protocol.data.StoreInfo
import io.yamsergey.dta.protocol.data.StoreKind
import io.yamsergey.dta.protocol.data.StoreList
import io.yamsergey.dta.sidecar.link.DataApi
import kotlinx.serialization.json.JsonPrimitive

/** Canned answers for the data models: what the sidekick would say, no socket. */
class FakeDataApi(override var recorded: Boolean = false) : DataApi {
    var stores = StoreList(emptyList())
    val prefs = mutableMapOf<String, List<PrefEntry>>()
    val schemas = mutableMapOf<String, DbSchema>()
    val rows = mutableMapOf<String, QueryPage>()
    val sets = mutableListOf<List<Any?>>()
    val queries = mutableListOf<Triple<String, String, Pair<Int, Int>>>()
    val execs = mutableListOf<Pair<String, String>>()
    var failure: Exception? = null
    var prefsAccess = Access.LIVE
    override var paused = false
    override var silent = false

    override fun list(): StoreList { failure?.let { throw it }; return stores }
    override fun readPrefs(store: String): PrefsContent { failure?.let { throw it }; return PrefsContent(store, prefs[store].orEmpty(), if (recorded) Access.FILE else prefsAccess, "") }
    override fun setPref(store: String, key: String, value: String, type: PrefType): DataWriteResult {
        failure?.let { throw it }
        sets += listOf(store, key, value, type)
        prefs[store] = prefs[store].orEmpty().map { if (it.key == key) PrefEntry(key, type, type.parse(value)) else it }
        return DataWriteResult(store, "$key = $value (${type.wireName})", Access.LIVE)
    }
    override fun schema(store: String): DbSchema { failure?.let { throw it }; return schemas.getValue(store) }
    override fun query(store: String, sql: String, offset: Int, limit: Int): QueryPage {
        failure?.let { throw it }
        queries += Triple(store, sql, offset to limit)
        val page = rows.getValue(store)
        return page.copy(rows = page.rows.drop(offset).take(limit), offset = offset)
    }
    override fun exec(store: String, sql: String): ExecResult { failure?.let { throw it }; execs += store to sql; return ExecResult(store, changed = 1, statement = sql) }

    companion object {
        fun store(kind: StoreKind, name: String, flavor: String, entries: Int? = null, size: Long? = null, access: Access = Access.LIVE) =
            StoreInfo("${kind.prefix}:$name", kind, name, "/data/$name", size, flavor, access, "", entries)

        fun text(s: String) = Cell(CellType.TEXT, s)
        fun int(n: Long) = Cell(CellType.INTEGER, n.toString())
        val NULL = Cell.NULL

        fun placesSchema() = DbSchema("db:weather.db", listOf(
            DbObject("saved_places", "table", columns = listOf(
                DbColumn("id", "TEXT", notNull = true, primaryKey = 1), DbColumn("name", "TEXT"), DbColumn("country", "TEXT"), DbColumn("position", "INTEGER"), DbColumn("addedAt", "INTEGER")), rowCount = 2),
            DbObject("forecast_cache", "table", columns = listOf(DbColumn("place", "TEXT", primaryKey = 1), DbColumn("json", "TEXT")), rowCount = 1),
            DbObject("log", "table", columns = listOf(DbColumn("line", "TEXT")), rowCount = 0),
            DbObject("saved_idx", "index", table = "saved_places"),
        ), room = true, access = Access.LIVE, accessNote = "")

        fun placesRows() = QueryPage("db:weather.db", listOf("id", "name", "country", "position", "addedAt"), listOf(
            listOf(text("oslo"), text("Oslo"), text("NO"), int(0), int(1_766_580_062_113)),
            listOf(text("lisbon"), text("Lisbon"), NULL, int(1), int(1_766_580_099_000)),
        ), 0, total = 2)

        @Suppress("unused") val unused = JsonPrimitive(0)
    }
}
