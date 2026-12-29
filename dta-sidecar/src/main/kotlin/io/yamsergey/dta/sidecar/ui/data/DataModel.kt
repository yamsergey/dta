package io.yamsergey.dta.sidecar.ui.data

import io.yamsergey.dta.present.Units
import io.yamsergey.dta.protocol.data.Access
import io.yamsergey.dta.protocol.data.PrefType
import io.yamsergey.dta.protocol.data.StoreInfo
import io.yamsergey.dta.protocol.data.StoreKind
import io.yamsergey.dta.sidecar.link.DataApi

private fun failure(what: String, e: Exception) = "Couldn't $what: ${e.message ?: e.javaClass.simpleName}"

/** Why the data is read from files and cannot be changed, in the words of the app's state. */
internal fun recordedWhy(app: String, paused: Boolean, silent: Boolean = false): String =
    "$app ${if (silent) "did not answer (it may be stalled)" else if (paused) "is paused by Android" else "isn't running"}: shown from its files, changes need the app running."

/** The app's stores by kind (feature 081, US4): databases, DataStore, SharedPreferences, each kind with its count or "None in this app". */
class DataListModel(private val api: DataApi, private val appLabel: String) {
    /** What a store opens as: its tables, its keys, or nothing (and [StoreRow.why]). */
    enum class Opens { TABLES, KEYS, NOTHING }

    class StoreRow(val info: StoreInfo, val subtitle: String, val opens: Opens, val why: String?) {
        val id: String get() = info.id
        val name: String get() = info.name
    }

    class Group(val title: String, val kind: StoreKind, val stores: List<StoreRow>) {
        // A DataStore the app has not opened and not written leaves no trace: "none in this app" would be a guess.
        val none: String? get() = if (stores.isNotEmpty()) null else if (kind == StoreKind.DATASTORE) "No DataStore file yet" else "None in this app"
    }

    data class State(
        val groups: List<Group> = emptyList(),
        val notes: List<String> = emptyList(),
        val recorded: Boolean = false,
        val note: String? = null,
        val error: String? = null,
        val loaded: Boolean = false,
    ) {
        /** The empty state of the section: read without a failure and the app has no store of any kind. */
        val noStores: Boolean get() = loaded && error == null && groups.all { it.stores.isEmpty() }
    }

    @Volatile var state = State()
        private set

    var onChange: () -> Unit = {}

    @Synchronized
    fun load() {
        try {
            val list = api.list()
            val rows = list.stores.map(::row)
            val groups = listOf(
                Group("Databases", StoreKind.DATABASE, rows.filter { it.info.kind == StoreKind.DATABASE }),
                Group("DataStore", StoreKind.DATASTORE, rows.filter { it.info.kind == StoreKind.DATASTORE }),
                Group("SharedPreferences", StoreKind.PREFS, rows.filter { it.info.kind == StoreKind.PREFS }),
            )
            state = State(groups, list.completeness.map { it.reason }, api.recorded,
                if (api.recorded) recordedWhy(appLabel, api.paused, api.silent) else null, loaded = true)
        } catch (e: Exception) {
            state = state.copy(error = failure("read the app's data", e), loaded = true)
        }
        onChange()
    }

    private fun row(info: StoreInfo): StoreRow {
        val unit = when (info.kind) { StoreKind.DATABASE -> "table"; else -> "key" }
        val subtitle = listOfNotNull(info.flavor, info.entries?.let { Units.count(it, unit) }, info.sizeBytes?.let(Units::bytes),
            "no file yet".takeIf { info.kind == StoreKind.DATASTORE && info.sizeBytes == null && info.access == Access.LIVE }).joinToString(" · ")
        return when {
            info.access == Access.UNREADABLE -> StoreRow(info, subtitle, Opens.NOTHING, info.accessNote.ifEmpty { "This store cannot be read now." })
            info.kind == StoreKind.DATASTORE && info.flavor == "proto" -> StoreRow(info, subtitle, Opens.NOTHING, "Proto DataStore: use DTA on your computer.")
            info.kind == StoreKind.DATABASE -> StoreRow(info, subtitle, Opens.TABLES, null)
            else -> StoreRow(info, subtitle, Opens.KEYS, null)
        }
    }
}

/** The keys of a preferences store with their type and value, and editing one through the running app. */
class KeyValueModel(private val api: DataApi, private val store: String, private val appLabel: String) {
    class Row(val key: String, val type: String, val display: String, val editText: String, val editable: Boolean)

    data class State(val rows: List<Row> = emptyList(), val readOnly: Boolean = false, val why: String? = null, val error: String? = null, val loaded: Boolean = false, val access: Access = Access.LIVE) {
        /** What saving does to this store, as the running app reaches it now. */
        val savedHow: String get() = if (access == Access.FILE) "written to the file: the app reads it on next open" else "saved through the app: it sees the new value at once"
    }

    @Volatile var state = State()
        private set

    var onChange: () -> Unit = {}

    @Synchronized
    fun load() {
        try {
            val content = api.readPrefs(store)
            val rows = content.entries.sortedBy { it.key }.map { e ->
                val text = (e.value as? kotlinx.serialization.json.JsonPrimitive)?.content ?: e.value.toString()
                val display = if (e.type == PrefType.STRING) "\"$text\"" else text
                Row(e.key, e.type.wireName, display, text, editable = !api.recorded)
            }
            state = State(rows, api.recorded, if (api.recorded) recordedWhy(appLabel, api.paused, api.silent) else null, loaded = true, access = content.access)
        } catch (e: Exception) {
            state = state.copy(error = failure("read $store", e), loaded = true)
        }
        onChange()
    }

    /** [key] as the store holds it now (the computer or the app may have written since the list was read); null: gone or unreadable. */
    @Synchronized
    fun fresh(key: String): Row? {
        load()
        return state.rows.firstOrNull { it.key == key }.takeIf { state.error == null }
    }

    /** Saves [text] under [key] with the key's own type; the app gets it at once. Returns what changed, in words. */
    @Synchronized
    fun save(key: String, text: String): String {
        check(!api.recorded) { recordedWhy(appLabel, api.paused, api.silent) }
        val row = state.rows.firstOrNull { it.key == key } ?: throw IllegalArgumentException("$key is not a key of this store")
        val type = PrefType.ofWire(row.type)
        type.parseFor(key, text)
        val result = api.setPref(store, key, text, type)
        load()
        return result.change
    }
}
