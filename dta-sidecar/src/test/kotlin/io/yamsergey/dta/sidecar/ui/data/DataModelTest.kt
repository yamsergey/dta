package io.yamsergey.dta.sidecar.ui.data

import io.yamsergey.dta.protocol.data.Access
import io.yamsergey.dta.protocol.data.PrefEntry
import io.yamsergey.dta.protocol.data.PrefType
import io.yamsergey.dta.protocol.data.StoreKind
import io.yamsergey.dta.protocol.data.StoreList
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import io.yamsergey.dta.sidecar.ui.data.FakeDataApi.Companion.store
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Data on the phone (feature 081, US4): the stores by kind with "none" lines, keys with type and value, editing through the running app. */
class DataModelTest {
    private fun api(recorded: Boolean = false) = FakeDataApi(recorded).also {
        it.stores = StoreList(listOf(
            store(StoreKind.DATABASE, "weather.db", "room", entries = 4, size = 4096),
            store(StoreKind.DATASTORE, "settings.preferences_pb", "preferences", entries = 2, size = 42),
        ))
        it.prefs["datastore:settings.preferences_pb"] = listOf(
            PrefEntry("last_place", PrefType.STRING, JsonPrimitive("oslo")), PrefEntry("units", PrefType.STRING, JsonPrimitive("metric")), PrefEntry("count", PrefType.INT, JsonPrimitive(3)),
        )
    }

    @Test
    fun `stores are listed by kind and a kind with none says so`() {
        val m = DataListModel(api(), "Weather")
        m.load()
        val groups = m.state.groups
        assertEquals(listOf("Databases", "DataStore", "SharedPreferences"), groups.map { it.title })
        assertEquals(listOf("weather.db"), groups[0].stores.map { it.name })
        assertEquals("room · 4 tables · 4.0 KB", groups[0].stores[0].subtitle)
        assertEquals("preferences · 2 keys · 42 B", groups[1].stores[0].subtitle)
        assertTrue(groups[2].stores.isEmpty())
        assertEquals("None in this app", groups[2].none)
        assertNull(groups[0].none)
    }

    @Test
    fun `a store that opens as keys or as tables and one that does not`() {
        val a = api()
        a.stores = StoreList(listOf(
            store(StoreKind.DATABASE, "a.db", "sqlite"), store(StoreKind.PREFS, "p", "plain", entries = 1), store(StoreKind.DATASTORE, "s.pb", "proto"),
            store(StoreKind.DATABASE, "enc.db", "sqlcipher", access = Access.UNREADABLE),
        ))
        val m = DataListModel(a, "Weather"); m.load()
        val all = m.state.groups.flatMap { it.stores }.associateBy { it.name }
        assertEquals(DataListModel.Opens.TABLES, all.getValue("a.db").opens)
        assertEquals(DataListModel.Opens.KEYS, all.getValue("p").opens)
        assertEquals(DataListModel.Opens.NOTHING, all.getValue("s.pb").opens)
        assertEquals("Proto DataStore: use DTA on your computer.", all.getValue("s.pb").why)
        assertEquals(DataListModel.Opens.NOTHING, all.getValue("enc.db").opens)
    }

    @Test
    fun `what the app could not see is stated`() {
        val a = api()
        a.stores = a.stores.copy(completeness = listOf(DegradationMarker("data", "the app's live objects cannot be seen: files only")))
        val m = DataListModel(a, "Weather"); m.load()
        assertEquals(listOf("the app's live objects cannot be seen: files only"), m.state.notes)
    }

    @Test
    fun `from files the list says why nothing can change`() {
        val m = DataListModel(api(recorded = true), "Weather")
        m.load()
        assertTrue(m.state.recorded)
        assertEquals("Weather isn't running: shown from its files, changes need the app running.", m.state.note)
        val live = DataListModel(api(), "Weather"); live.load()
        assertNull(live.state.note)
    }

    @Test
    fun `an app that does not answer is not said to be paused by Android`() {
        val a = api(recorded = true).also { it.paused = true; it.silent = true }
        val m = DataListModel(a, "Weather")
        m.load()
        assertEquals("Weather did not answer (it may be stalled): shown from its files, changes need the app running.", m.state.note)
    }

    @Test
    fun `an app Android paused is said to be paused, not to be stopped`() {
        val a = api(recorded = true).also { it.paused = true }
        val m = DataListModel(a, "Weather"); m.load()
        assertEquals("Weather is paused by Android: shown from its files, changes need the app running.", m.state.note)
        val k = KeyValueModel(a, "datastore:settings.preferences_pb", "Weather"); k.load()
        assertEquals("Weather is paused by Android: shown from its files, changes need the app running.", k.state.why)
        assertEquals(k.state.why, assertFailsWith<IllegalStateException> { k.save("units", "x") }.message)
        val section = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()
        assertTrue("dataCount = \"\"" in section.substringAfter("content.removeAllViews()"), "a section does not show the count of the one before")
    }

    @Test
    fun `a failure states what and why and keeps what was shown`() {
        val a = api()
        val m = DataListModel(a, "Weather"); m.load()
        a.failure = IllegalStateException("the app is paused")
        m.load()
        assertTrue(m.state.error!!.contains("the app is paused"), m.state.error)
        assertEquals(2, m.state.groups.flatMap { it.stores }.size)
    }

    @Test
    fun `keys show their type and value`() {
        val k = KeyValueModel(api(), "datastore:settings.preferences_pb", "Weather")
        k.load()
        assertEquals(listOf("count", "last_place", "units"), k.state.rows.map { it.key }, "sorted by key")
        val units = k.state.rows.first { it.key == "units" }
        assertEquals("string", units.type)
        assertEquals("\"metric\"", units.display)
        assertEquals("metric", units.editText)
        assertEquals("3", k.state.rows.first { it.key == "count" }.display)
    }

    @Test
    fun `saving a value goes through the app with the key's own type and reloads`() {
        val a = api()
        val k = KeyValueModel(a, "datastore:settings.preferences_pb", "Weather"); k.load()
        val change = k.save("units", "imperial")
        assertEquals<List<List<Any?>>>(listOf(listOf("datastore:settings.preferences_pb", "units", "imperial", PrefType.STRING)), a.sets)
        assertEquals("units = imperial (string)", change)
        assertEquals("imperial", k.state.rows.first { it.key == "units" }.editText)
    }

    @Test
    fun `a value that does not fit the type is refused with the type's words and nothing is sent`() {
        val a = api()
        val k = KeyValueModel(a, "datastore:settings.preferences_pb", "Weather"); k.load()
        val e = assertFailsWith<IllegalArgumentException> { k.save("count", "many") }
        assertTrue(e.message!!.contains("int"), e.message)
        assertTrue(a.sets.isEmpty())
    }

    @Test
    fun `from files nothing can change and the reason is the app is not running`() {
        val a = api(recorded = true)
        val k = KeyValueModel(a, "datastore:settings.preferences_pb", "Weather"); k.load()
        assertTrue(k.state.readOnly)
        val e = assertFailsWith<IllegalStateException> { k.save("units", "imperial") }
        assertTrue(e.message!!.contains("isn't running"), e.message)
        assertTrue(a.sets.isEmpty())
        assertFalse(k.state.rows.any { it.editable })
    }

    @Test
    fun `the sheet says how this store is written`() {
        val a = api()
        val k = KeyValueModel(a, "datastore:settings.preferences_pb", "Weather"); k.load()
        assertEquals("saved through the app: it sees the new value at once", k.state.savedHow)
        a.prefsAccess = Access.FILE
        k.load()
        assertEquals("written to the file: the app reads it on next open", k.state.savedHow)
    }

    @Test
    fun `an open DataStore with no file says so and none at all says no file`() {
        val a = api()
        a.stores = StoreList(listOf(FakeDataApi.store(StoreKind.DATASTORE, "settings.preferences_pb", "preferences")))
        val m = DataListModel(a, "Weather"); m.load()
        assertEquals("preferences · no file yet", m.state.groups[1].stores.single().subtitle)
        assertEquals("None in this app", m.state.groups[2].none)
        a.stores = StoreList(emptyList())
        m.load()
        assertEquals("No DataStore file yet", m.state.groups[1].none)
    }
}
