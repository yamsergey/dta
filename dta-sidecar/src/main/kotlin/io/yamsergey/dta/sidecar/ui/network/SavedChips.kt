package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.protocol.network.QueryLine
import io.yamsergey.dta.protocol.network.SyncedFilters
import io.yamsergey.dta.sidecar.link.FiltersApi

/** Where the "off on this phone" choices are kept: apart from the synced file, so a sync never undoes them. */
interface OffStore {
    fun read(): Set<String>
    fun write(words: Set<String>)
}

/**
 * The computer's saved filters on the phone (feature 081 FR-014): the chips of the row "From your computer". They apply
 * by default, as in the plugin and the CLI; a tap turns one off on this phone only (kept in [off], never sent back);
 * a filter the device cannot parse shows its problem and does not apply. A filter that is no longer synced is gone, and
 * its off choice with it. Plain Kotlin: the screen reads [view] and is told through [listen].
 */
class SavedChips(private val api: FiltersApi, private val off: OffStore) {
    class Chip(val word: String, val on: Boolean, val problem: String?)

    class View(val chips: List<Chip>, val syncedAtMs: Long?) {
        val onCount: Int get() = chips.count { it.on }
        val offHere: Int get() = chips.count { !it.on && it.problem == null }
        val notApplied: Int get() = chips.count { it.problem != null }

        /** "synced 12:20" in [zone]; null when the computer gave no time. */
        fun syncedLabel(zone: java.util.TimeZone): String? = syncedAtMs?.let {
            val c = java.util.Calendar.getInstance(zone).apply { timeInMillis = it }
            "synced %02d:%02d".format(c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE))
        }

        /** "2 saved filters on", "1 saved filter on (1 off on this phone, 1 not applied)". */
        val summary: String
            get() {
                val parts = listOfNotNull(offHere.takeIf { it > 0 }?.let { "$it off on this phone" }, notApplied.takeIf { it > 0 }?.let { "$it not applied" })
                return "$onCount saved filter${if (onCount == 1) "" else "s"} on" + if (parts.isEmpty()) "" else " (${parts.joinToString(", ")})"
            }
    }

    @Volatile
    var view: View? = null
        private set

    /** Why the device's file could not be read, or null; what was shown stays. */
    @Volatile
    var error: String? = null
        private set

    /** Whether [load] has answered once for the kind of source ([FiltersApi.recorded]) it asked. */
    private var loadedFrom: Boolean? = null
    private var synced = SyncedFilters()
    private var registration: AutoCloseable? = null

    /** Reads the device's file and shows it; a failure keeps what was shown and says why. */
    @Synchronized
    fun load() {
        try {
            apply(api.read())
            error = null
            loadedFrom = api.recorded
        } catch (e: Exception) {
            error = "Couldn't read the filters from your computer: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** Reads again only when nothing was read yet or the source changed (the app started or stopped); a push keeps it current otherwise. */
    @Synchronized
    fun loadIfNeeded() {
        if (loadedFrom != api.recorded || error != null) load()
    }

    /** A sync arrived (or was read): the row shows it. Off choices of filters no longer synced are forgotten. */
    @Synchronized
    fun apply(filters: SyncedFilters) {
        synced = filters
        val stored = off.read()
        val kept = stored intersect filters.words.toSet()
        if (kept != stored) off.write(kept)
        view = if (filters.words.isEmpty()) null else View(filters.words.map { w ->
            val problem = problemOf(w)
            Chip(w, on = problem == null && w !in kept, problem = problem)
        }, filters.syncedAtMs)
    }

    /** Turns [word] off or on on this phone; nothing for a word the device cannot parse or one not synced. */
    @Synchronized
    fun toggle(word: String) {
        val chip = view?.chips?.firstOrNull { it.word == word } ?: return
        if (chip.problem != null) return
        val now = off.read()
        off.write(if (word in now) now - word else now + word)
        apply(synced)
    }

    /** The words to apply to a query: synced, parsed and not turned off here, in the computer's order. */
    fun applied(): List<String> = view?.chips?.filter { it.on }?.map { it.word }.orEmpty()

    /** Calls [onChange] after every sync the app pushes, saying whether what is applied to a query is different now. */
    @Synchronized
    fun listen(onChange: (appliedChanged: Boolean) -> Unit) {
        registration?.close()
        registration = api.onChanged { filters ->
            val before = applied()
            apply(filters)
            error = null
            loadedFrom = api.recorded
            onChange(applied() != before)
        }
    }

    @Synchronized
    fun close() {
        registration?.close()
        registration = null
    }

    private fun problemOf(word: String): String? =
        QueryLine.parse(word).problems.firstOrNull()?.let { "$word: ${it.message}" }
}
