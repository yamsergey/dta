package io.yamsergey.dta.sidecar.ui.data

/**
 * What each Data screen says, to tell one read from the next: the screens are read again while shown and built again only
 * when this changed (D-400).
 */
val DataListModel.State.shape: Any get() = listOf(
    note, error, notes, loaded,
    groups.map { g -> listOf(g.title, g.none, g.stores.map { listOf(it.id, it.name, it.subtitle, it.opens, it.why) }) },
)

val KeyValueModel.State.shape: Any get() = listOf(error, readOnly, why, loaded, rows.map { listOf(it.key, it.type, it.display, it.editable) })

val TablesModel.State.shape: Any get() = listOf(note, error, loaded, tables.map { it.name to it.subtitle })

val TableModel.State.shape: Any get() = listOf(
    count, error, readOnlyReason, hasMore, columns,
    rows.map { r -> r.cells.map { listOf(it.column, it.cell.type, it.text, it.date) } },
)
