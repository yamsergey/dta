package io.yamsergey.dta.sidecar.ui.network

/** The rows a ListView draws: a copy replaced only by [publish] on the main thread, so the count never changes between two of its calls. */
class RowsSnapshot<T> {
    @Volatile private var rows: List<T> = emptyList()

    val count: Int get() = rows.size

    fun publish(next: List<T>) { rows = next }

    fun get(position: Int): T = rows[position]

    fun getOrNull(position: Int): T? = rows.getOrNull(position)
}
