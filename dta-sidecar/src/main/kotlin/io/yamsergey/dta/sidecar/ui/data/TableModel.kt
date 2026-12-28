package io.yamsergey.dta.sidecar.ui.data

import io.yamsergey.dta.present.Clock
import io.yamsergey.dta.present.Units
import io.yamsergey.dta.present.network.DataTrees
import io.yamsergey.dta.protocol.data.Cell
import io.yamsergey.dta.protocol.data.CellType
import io.yamsergey.dta.protocol.data.DbObject
import io.yamsergey.dta.protocol.data.SqlStatements
import io.yamsergey.dta.sidecar.link.DataApi
import java.util.TimeZone

private fun failure(what: String, e: Exception) = "Couldn't $what: ${e.message ?: e.javaClass.simpleName}"

/** The tables of a database with their row counts. */
class TablesModel(private val api: DataApi, private val store: String, private val appLabel: String) {
    class Table(val name: String, val subtitle: String)

    data class State(val tables: List<Table> = emptyList(), val error: String? = null, val loaded: Boolean = false, val note: String? = null)

    @Volatile var state = State()
        private set

    @Synchronized
    fun load() {
        state = try {
            val tables = api.schema(store).objects.filter { it.type == "table" }.sortedBy { it.name }
                .map { Table(it.name, it.rowCount?.let { n -> Units.count(n, "row") } ?: "") }
            State(tables, loaded = true, note = if (api.recorded) recordedWhy(appLabel, api.paused, api.silent) else null)
        } catch (e: Exception) {
            state.copy(error = failure("read $store", e), loaded = true)
        }
    }
}

/**
 * One table (feature 081, US4): rows by pages through `data_db_query`, milliseconds also as dates, long text and JSON
 * that open formatted, and edit or delete of a row by its primary key through `data_db_exec`; nothing can change when the
 * app is not running or the table has no primary key, and the model says why.
 */
class TableModel(
    private val api: DataApi,
    private val store: String,
    private val table: String,
    private val appLabel: String,
    private val zone: TimeZone = TimeZone.getDefault(),
    private val pageSize: Int = PAGE,
) {
    class CellView(val column: String, val cell: Cell, val text: String, val date: String?, val json: Boolean, val long: Boolean) {
        val isNull: Boolean get() = cell.type == CellType.NULL
    }

    class Row(val cells: List<CellView>)

    data class State(
        val columns: List<String> = emptyList(),
        val rows: List<Row> = emptyList(),
        val total: Int? = null,
        val hasMore: Boolean = false,
        val readOnlyReason: String? = null,
        val error: String? = null,
        val loaded: Boolean = false,
    ) {
        val count: String get() = Units.count(total ?: rows.size, "row")
    }

    @Volatile var state = State()
        private set

    var onChange: () -> Unit = {}

    private var obj: DbObject? = null

    private fun sql(offset: Int, limit: Int) = "SELECT * FROM ${SqlStatements.identifier(table)} LIMIT $limit OFFSET $offset"

    /** The first page, or again as many rows as are shown. */
    @Synchronized
    fun load() = read(maxOf(pageSize, state.rows.size))

    /** [row] as the table holds it now, found by its primary key (rows without one are as read); null: gone or unreadable. */
    @Synchronized
    fun fresh(row: Row): Row? {
        load()
        if (state.error != null) return null
        if (obj?.columns?.any { it.primaryKey > 0 } != true) return row
        val key = where(row)
        return state.rows.firstOrNull { where(it) == key }
    }

    @Synchronized
    fun loadMore() {
        if (!state.hasMore) return
        try {
            val page = api.query(store, sql(state.rows.size, pageSize), state.rows.size, pageSize)
            val more = state.rows + page.rows.map(::row)
            state = state.copy(rows = more, hasMore = more.size < total(page.total), total = total(page.total), error = null)
        } catch (e: Exception) {
            state = state.copy(error = failure("read more rows", e))
        }
        onChange()
    }

    private fun total(fromPage: Int?): Int = fromPage ?: obj?.rowCount?.toInt() ?: Int.MAX_VALUE

    private fun read(limit: Int) {
        try {
            if (obj == null) obj = api.schema(store).objects.firstOrNull { it.name == table && it.type == "table" }
            val page = api.query(store, sql(0, limit), 0, limit)
            val rows = page.rows.map(::row)
            val total = page.total ?: obj?.rowCount?.toInt()
            state = State(page.columns, rows, total, hasMore = rows.size < (total ?: rows.size), readOnlyReason = reason(), loaded = true)
        } catch (e: Exception) {
            state = state.copy(error = failure("read $table", e), loaded = true)
        }
        onChange()
    }

    private fun reason(): String? = when {
        api.recorded -> recordedWhy(appLabel, api.paused, api.silent)
        obj?.columns?.any { it.primaryKey > 0 } != true -> "The table has no primary key: rows cannot be told apart, so they cannot be changed here."
        else -> null
    }

    private fun row(cells: List<Cell>, columns: List<String> = state.columns.ifEmpty { obj?.columns?.map { it.name }.orEmpty() }): Row =
        Row(cells.mapIndexed { i, c -> view(columns.getOrElse(i) { "#$i" }, c) })

    private fun view(column: String, cell: Cell): CellView {
        val text = when (cell.type) {
            CellType.NULL -> "null"
            CellType.BLOB -> "blob ${cell.size ?: 0} B" + if (cell.truncated) " (first bytes ${cell.value})" else ""
            else -> cell.value.orEmpty()
        }
        val date = if (cell.type == CellType.INTEGER) cell.value?.toLongOrNull()?.takeIf { it in MIN_MS..MAX_MS }?.let { Clock.dateTime(it, zone) } else null
        val json = cell.type == CellType.TEXT && text.length > 1 && DataTrees.json(text) != null
        return CellView(column, cell, text, date, json, long = cell.type == CellType.TEXT && text.length > LONG_TEXT)
    }

    private fun checkChangeable() {
        state.readOnlyReason?.let { throw IllegalStateException(it) }
    }

    private fun where(row: Row): String {
        val keys = obj!!.columns.filter { it.primaryKey > 0 }.sortedBy { it.primaryKey }
        return keys.joinToString(" AND ") { k ->
            val cell = row.cells.first { it.column == k.name }.cell
            SqlStatements.identifier(k.name) + " = " + SqlStatements.literal(cell)
        }
    }

    /** Sets [column] of [row] to [text] (null: NULL), typed like the column. */
    @Synchronized
    fun edit(row: Row, column: String, text: String?) {
        checkChangeable()
        val declared = obj!!.columns.firstOrNull { it.name == column }?.type.orEmpty().uppercase()
        val literal = when {
            text == null -> "NULL"
            "INT" in declared -> (text.toLongOrNull() ?: throw IllegalArgumentException("$column takes a whole number; got \"$text\"")).toString()
            "REAL" in declared || "FLOA" in declared || "DOUB" in declared -> (text.toDoubleOrNull() ?: throw IllegalArgumentException("$column takes a number; got \"$text\"")).toString()
            else -> SqlStatements.literal(Cell(CellType.TEXT, text))
        }
        api.exec(store, "UPDATE ${SqlStatements.identifier(table)} SET ${SqlStatements.identifier(column)} = $literal WHERE ${where(row)}")
        read(maxOf(pageSize, state.rows.size))
    }

    /** Deletes [row]; the screen asks first. */
    @Synchronized
    fun delete(row: Row) {
        checkChangeable()
        api.exec(store, "DELETE FROM ${SqlStatements.identifier(table)} WHERE ${where(row)}")
        read(maxOf(pageSize, state.rows.size))
    }

    companion object {
        const val PAGE = 50
        const val LONG_TEXT = 200
        private const val MIN_MS = 946_684_800_000L // 2000-01-01
        private const val MAX_MS = 4_102_444_800_000L // 2100-01-01

        /** A table with columns when there is room (the two-pane width), cards on a phone. */
        fun asColumns(widthDp: Int): Boolean = widthDp >= 600
    }
}
