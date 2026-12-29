package io.yamsergey.dta.sidecar.ui.vm

import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import io.yamsergey.dta.present.network.NodeKind
import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.data.ViewModelPart
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import io.yamsergey.dta.sidecar.ui.vm.FakeRuntimeApi.Companion.prop
import io.yamsergey.dta.sidecar.ui.vm.FakeRuntimeApi.Companion.vm
import kotlinx.serialization.json.JsonPrimitive
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ViewModels on the phone (feature 081, US5): the live ones by owner screen with the framework's folded; their state read on open and refresh, simple values settable. */
class ViewModelModelTest {
    private val utc = TimeZone.getTimeZone("UTC")

    private fun api(running: Boolean = true) = FakeRuntimeApi(running).also {
        it.list = ViewModelList(listOf(
            vm("vm1", "io.example.PlacesViewModel", "back stack entry places", prop("state", "PlacesState"), prop("saved", "List (1)")),
            vm("vm2", "io.example.ForecastViewModel", "back stack entry forecast", prop("state", "ForecastState")),
            vm("vm3", "androidx.lifecycle.SavedStateHandlesVM", "back stack entry places"),
            vm("vm4", "androidx.navigation.NavControllerViewModel", "activity MainActivity"),
            vm("vm5", "dagger.hilt.android.internal.lifecycle.HiltViewModelFactory\$ActivityCreatorEntryPoint", null),
            vm("vm6", "io.example.SettingsViewModel", "back stack entry places", prop("units", "Units")),
        ))
        it.parts["vm1"] = FakeRuntimeApi.placesPart()
    }

    @Test
    fun `the framework line names only what is there`() {
        fun line(vararg classes: String): String? {
            val a = FakeRuntimeApi()
            a.list = io.yamsergey.dta.protocol.data.ViewModelList(classes.mapIndexed { i, c -> FakeRuntimeApi.vm("f$i", c, null) })
            return ViewModelListModel(a, "Markets").also { it.load() }.state.frameworkLine
        }
        assertEquals("Show 1 framework ViewModel (navigation)", line("androidx.navigation.NavControllerViewModel"))
        assertEquals("Show 2 framework ViewModels (Hilt, saved state)", line("dagger.hilt.android.internal.managers.Holder", "androidx.lifecycle.SavedStateHandlesVM"))
        assertEquals("Show 1 framework ViewModel", line("androidx.compose.ui.SomethingViewModel"))
    }

    @Test
    fun `the live ViewModels are listed by the screen that owns them`() {
        val m = ViewModelListModel(api(), "Weather"); m.load()
        assertEquals(listOf("back stack entry forecast", "back stack entry places"), m.state.groups.map { it.title })
        assertEquals(listOf("PlacesViewModel", "SettingsViewModel"), m.state.groups[1].items.map { it.name })
        assertEquals("state PlacesState · saved List (1)", m.state.groups[1].items[0].subtitle)
        assertEquals("vm1", m.state.groups[1].items[0].id)
    }

    @Test
    fun `framework ViewModels are folded behind one line with their count`() {
        val m = ViewModelListModel(api(), "Weather"); m.load()
        assertEquals(3, m.state.framework.size)
        assertEquals("Show 3 framework ViewModels (Hilt, navigation, saved state)", m.state.frameworkLine)
        assertEquals(listOf("SavedStateHandlesVM", "NavControllerViewModel"), m.state.framework.take(2).map { it.name })
        assertEquals("Hide 3 framework ViewModels", m.state.copy(showFramework = true).frameworkLine)
        assertTrue(m.state.groups.flatMap { it.items }.none { it.name == "SavedStateHandlesVM" })
    }

    @Test
    fun `the framework's are grouped by owner screen as the app's are`() {
        val m = ViewModelListModel(api(), "Weather"); m.load()
        assertEquals(listOf("activity MainActivity", "back stack entry places", "No owner known"), m.state.frameworkGroups.map { it.title })
        assertEquals(listOf(listOf("NavControllerViewModel"), listOf("SavedStateHandlesVM"), listOf("HiltViewModelFactory\$ActivityCreatorEntryPoint")), m.state.frameworkGroups.map { g -> g.items.map { it.name } })
    }

    @Test
    fun `a list with no framework ViewModel has no fold line`() {
        val a = api(); a.list = ViewModelList(listOf(vm("vm1", "io.example.A", "x")))
        val m = ViewModelListModel(a, "Weather"); m.load()
        assertNull(m.state.frameworkLine)
    }

    @Test
    fun `an app that is not running says it has to be opened`() {
        val m = ViewModelListModel(api(running = false), "Weather"); m.load()
        assertEquals("Open Weather to read its ViewModels.", m.state.needsApp)
        assertTrue(m.state.groups.isEmpty())
    }

    @Test
    fun `an app that did not answer is not asked to be opened`() {
        val a = api(running = false); a.silent = true
        val m = ViewModelListModel(a, "Weather"); m.load()
        assertEquals("Weather did not answer (it may be stalled): its ViewModels are read when it answers again.", m.state.needsApp)
    }

    @Test
    fun `an empty answer and what could not be seen are stated`() {
        val a = api(); a.list = ViewModelList(emptyList(), listOf(DegradationMarker("runtime", "ViewModels cannot be found: no live objects")), note = "No ViewModels alive.")
        val m = ViewModelListModel(a, "Weather"); m.load()
        assertEquals("No ViewModels alive.", m.state.empty)
        assertEquals(listOf("ViewModels cannot be found: no live objects"), m.state.notes)
    }

    @Test
    fun `a failure states what and why`() {
        val a = api(); a.failure = IllegalStateException("paused")
        val m = ViewModelListModel(a, "Weather"); m.load()
        assertTrue(m.state.error!!.contains("paused"), m.state.error)
    }

    private fun state(a: FakeRuntimeApi = api(), now: Long = 1_766_580_245_000L, id: String = "vm1") = StateModel(a, id, "Weather", utc, { now })

    @Test
    fun `the state is read on open with its read time and shown as a tree with counts`() {
        val m = state(); m.load()
        assertEquals("read 12:44:05", m.state.readAt)
        assertEquals("PlacesViewModel", m.state.title)
        val tree = m.state.json!!
        assertEquals("{1}", tree.root!!.summary)
        tree.expandAll()
        val rows = tree.treeRows().associate { it.node.path to it.node.summary }
        assertEquals("{4}", rows["$.state"])
        assertEquals("{4} query \"osl\" · searching false · error null · results [2]", tree.summary(tree.treeRows().first { it.node.path == "$.state" }.node))
        assertEquals("\"osl\"", rows["$.state.query"])
        assertEquals("[2]", rows["$.state.results"])
    }

    @Test
    fun `a reference reads as an arrow to its class and null as null, not as texts`() {
        // What runtime_viewmodel answers (detailed): a reference's value is its class name; a null value comes as no value.
        val a = api()
        a.parts["vm1"] = FakeRuntimeApi.placesPart().let { p -> p.copy(children = listOf(
            PropertyInfo("net", "reference", "Net", JsonPrimitive("io.example.data.Net"), false, "a reference", name = "net"),
            PropertyInfo("alert", "stateflow", "null", null, true, name = "alert"),
            PropertyInfo("title", "field", "String", null, true, name = "title"),
            PropertyInfo("savedState", "savedstate", "SavedStateHandle", null, false, name = "savedState", short = "SavedStateHandle (2)", part = "vm1/savedState"),
        )) }
        val m = state(a); m.load()
        val json = m.state.json!!
        json.expandAll()
        val rows = json.treeRows().drop(1).associate { it.node.key to (it.node.kind to json.summary(it.node)) }
        assertEquals(NodeKind.ELEMENT to "→ Net", rows["net"])
        assertEquals(NodeKind.NULL to "null", rows["alert"])
        assertEquals(NodeKind.NULL to "null", rows["title"])
        assertEquals(NodeKind.ELEMENT to "SavedStateHandle (2)", rows["savedState"])
        assertTrue(json.graph().cards.first().rows.first().text == "→ Net")
        assertTrue("io.example.data.Net" in json.formatted, "Formatted keeps the class's full name, as the plugin's viewer does")
    }

    @Test
    fun `a list the app answered in part reads with its real size, as in the plugin's Runtime`() {
        fun cut(part: String, shown: Int, left: Int) = io.yamsergey.dta.protocol.answers.OmittedItem(
            io.yamsergey.dta.protocol.answers.OmittedItem.ITEMS, count = left, next = shown.toString(), part = part)
        val two = kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2)))
        val a = api()
        a.parts["vm1"] = FakeRuntimeApi.placesPart().let { p -> p.copy(children = listOf(
            PropertyInfo("ids", "stateflow", "ArrayList", two, false, name = "ids", omitted = listOf(cut("vm1/ids", 2, 498))),
            PropertyInfo("state", "stateflow", "S", kotlinx.serialization.json.buildJsonObject { put("results", two) }, false, name = "state",
                omitted = listOf(cut("vm1/state/results", 2, 298))),
        )) }
        val m = state(a); m.load()
        val json = m.state.json!!
        json.expandAll()
        val rows = json.treeRows().associate { it.node.path to json.summary(it.node) }
        assertEquals("[500] 1, 2", rows["$.ids"])
        // The sheet of a node and the graph's cards say the same size.
        fun node(path: String) = json.treeRows().first { it.node.path == path }.node
        assertEquals(listOf("[500]", "[300]"), listOf(node("$.ids").summary, node("$.state.results").summary))
        assertEquals("[300] 1, 2", rows["$.state.results"])
        // The object around it counts the list as the app has it, as the plugin's cell does.
        assertEquals("{1} results [300]", rows["$.state"])
    }

    @Test
    fun `refresh reads again and nothing is watched`() {
        val a = api(); var now = 1_766_580_245_000L
        val m = StateModel(a, "vm1", "Weather", utc, { now }); m.load()
        assertEquals(1, a.reads)
        now += 5_000
        m.load()
        assertEquals(2, a.reads)
        assertEquals("read 12:44:10", m.state.readAt)
        Thread.sleep(50)
        assertEquals(2, a.reads, "no timer reads it again")
    }

    @Test
    fun `simple values of an editable state holder can be set and the others say why not`() {
        val m = state(); m.load()
        assertEquals(null, m.whyNotEditable("$.state.query"))
        assertEquals(null, m.whyNotEditable("$.state.searching"))
        assertEquals(null, m.whyNotEditable("$.state.error"))
        assertTrue(m.whyNotEditable("$.state")!!.contains("simple value"), "an object is not a simple value")
        assertTrue(m.whyNotEditable("$.state.results[0].name")!!.contains("list"), m.whyNotEditable("$.state.results[0].name"))
    }

    @Test
    fun `a property that is not editable says its own reason`() {
        val a = api()
        a.parts["vm1"] = FakeRuntimeApi.placesPart(editable = false).let { p -> p.copy(children = p.children.map { it.copy(note = "a plain field of a final class", settable = null) }) }
        val m = state(a); m.load()
        assertEquals("a plain field of a final class", m.whyNotEditable("$.state.query"))
    }

    @Test
    fun `setting a string sends the path of the property with a JSON string and reads again`() {
        val a = api(); val m = state(a); m.load()
        val change = m.set("$.state.query", "osl o")
        assertEquals(listOf(Triple("vm1", "state.query", JsonPrimitive("osl o") as kotlinx.serialization.json.JsonElement)), a.sets)
        assertTrue(change.contains("state.query"))
        assertEquals(2, a.reads)
    }

    @Test
    fun `numbers and booleans are sent as such and null is set by JSON text`() {
        val a = api()
        a.parts["vm1"] = FakeRuntimeApi.placesPart().let { p -> p.copy(children = listOf(PropertyInfo("state", "stateflow", "S", kotlinx.serialization.json.buildJsonObject {
            put("count", JsonPrimitive(3)); put("on", JsonPrimitive(false)); put("note", JsonPrimitive(null as String?))
        }, true, null, name = "state", short = "S", settable = listOf("state.count", "state.on", "state.note")))) }
        val m = state(a); m.load()
        m.set("$.state.count", "42"); m.set("$.state.on", "true"); m.set("$.state.note", "\"hi\"")
        assertEquals(listOf<kotlinx.serialization.json.JsonElement>(JsonPrimitive(42), JsonPrimitive(true), JsonPrimitive("hi")), a.sets.map { it.third })
        assertFailsWith<IllegalArgumentException> { m.set("$.state.count", "many") }
        assertFailsWith<IllegalArgumentException> { m.set("$.state.on", "maybe") }
        assertEquals(3, a.sets.size, "refused values are not sent")
    }

    @Test
    fun `null in a string field sets null and the word in quotes sets the word`() {
        val a = api(); val m = state(a); m.load()
        m.set("$.state.query", "null"); m.set("$.state.query", "\"null\"")
        assertEquals(listOf<kotlinx.serialization.json.JsonElement>(kotlinx.serialization.json.JsonNull, JsonPrimitive("null")), a.sets.map { it.third })
    }

    @Test
    fun `a number or a boolean that holds a value can be set to null`() {
        val a = api()
        a.parts["vm1"] = FakeRuntimeApi.placesPart().let { p -> p.copy(children = listOf(PropertyInfo("state", "stateflow", "S", kotlinx.serialization.json.buildJsonObject {
            put("cachedAt", JsonPrimitive(5)); put("on", JsonPrimitive(true))
        }, true, null, name = "state", short = "S", settable = listOf("state.cachedAt", "state.on")))) }
        val m = state(a); m.load()
        m.set("$.state.cachedAt", "null"); m.set("$.state.on", "null")
        assertEquals(listOf<kotlinx.serialization.json.JsonElement>(kotlinx.serialization.json.JsonNull, kotlinx.serialization.json.JsonNull), a.sets.map { it.third })
    }

    @Test
    fun `a value that cannot be set is refused with its reason and nothing is sent`() {
        val a = api(); val m = state(a); m.load()
        val e = assertFailsWith<IllegalStateException> { m.set("$.state.results[0].name", "x") }
        assertTrue(e.message!!.contains("list"), e.message)
        assertTrue(a.sets.isEmpty())
    }

    @Test
    fun `an app that is not running cannot show or set state`() {
        val a = api(running = false); val m = state(a); m.load()
        assertEquals("Open Weather to read its ViewModels.", m.state.needsApp)
        assertFalse(m.state.json != null)
        assertFailsWith<IllegalStateException> { m.set("$.state.query", "x") }
    }

    @Test
    fun `a failure keeps the last state and says why`() {
        val a = api(); val m = state(a); m.load()
        a.failure = IllegalStateException("the ViewModel is gone")
        m.load()
        assertTrue(m.state.error!!.contains("the ViewModel is gone"), m.state.error)
        assertTrue(m.state.json != null)
    }

    @Test
    fun `the state has the three JSON modes of a network body and the chosen one is remembered across reads`() {
        val dir = java.nio.file.Files.createTempDirectory("dta-vm-settings").toFile()
        try {
            val settings = io.yamsergey.dta.sidecar.settings.SidecarSettings(java.io.File(dir, "settings.json"))
            val a = api()
            val m = StateModel(a, "vm1", "Weather", utc, { 1_766_580_245_000L }, settings = settings); m.load()
            val json = m.state.json!!
            assertEquals(io.yamsergey.dta.sidecar.settings.JsonMode.entries, json.modes, "Formatted, Tree and Graph")
            json.select(io.yamsergey.dta.sidecar.settings.JsonMode.GRAPH)
            m.load()
            assertEquals(io.yamsergey.dta.sidecar.settings.JsonMode.GRAPH, m.state.json!!.mode, "still Graph after reading again")
            val other = StateModel(a, "vm1", "Weather", utc, { 1_766_580_245_000L }, settings = io.yamsergey.dta.sidecar.settings.SidecarSettings(java.io.File(dir, "settings.json"))); other.load()
            assertEquals(io.yamsergey.dta.sidecar.settings.JsonMode.GRAPH, other.state.json!!.mode, "and in a later session, as for Network bodies")
        } finally { dir.deleteRecursively() }
    }
    @Test
    fun `only the framework's ViewModels alive is said of the app's own`() {
        val a = api(); a.list = ViewModelList(listOf(vm("vm1", "androidx.navigation.NavControllerViewModel", "x")))
        val m = ViewModelListModel(a, "Weather"); m.load()
        assertEquals("The app has no ViewModels of its own alive now.", m.state.noneOfItsOwn)
        a.list = ViewModelList(listOf(vm("vm2", "io.example.A", "x"), vm("vm1", "androidx.navigation.NavControllerViewModel", "x")))
        m.load()
        assertNull(m.state.noneOfItsOwn)
        a.list = ViewModelList(emptyList(), note = "No ViewModels alive.")
        m.load()
        assertNull(m.state.noneOfItsOwn)
    }

    @Test
    fun `a screen built again takes the read over and reads nothing`() {
        val a = api()
        val before = state(a); before.load()
        val reads = a.reads
        val after = state(a)
        after.restore(before.keep()!!)
        assertEquals(before.state, after.state)
        assertEquals(reads, a.reads)
        after.set("$.state.query", "bergen")
        assertEquals(1, a.sets.size, "and what can be set is still known")
        assertNull(state(a).keep(), "nothing read, nothing to take over")
    }


    private fun cutApi() = api().also { a ->
        val first = JsonArray((0 until 200).map { JsonObject(mapOf("id" to JsonPrimitive(it))) })
        a.parts["vm1"] = FakeRuntimeApi.placesPart().copy(children = listOf(
            PropertyInfo("products", "stateflow", "ArrayList", first, false, name = "products", omitted = listOf(OmittedItem(OmittedItem.ITEMS, count = 250, next = "200", part = "vm1/products", list = "products"))),
        ))
        fun page(from: Int, to: Int) = ViewModelPart("vm1/products", "products", "ArrayList", "stateflow", "List (450)", value = JsonArray((from until to).map { JsonObject(mapOf("id" to JsonPrimitive(it))) }), offset = from, total = 450)
        a.pages["vm1/products" to 200] = page(200, 400)
        a.pages["vm1/products" to 400] = page(400, 450)
    }

    @Test
    fun `a cut list says how many are shown and offers the rest, in the tree and in Formatted`() {
        val m = state(cutApi()); m.load()
        val json = m.state.json!!
        val rows = json.treeRows()
        val more = rows.single { it.more != null }
        assertEquals("200 shown · 250 more", more.more!!.text)
        assertEquals("200 shown · 250 more ·", more.more!!.before)
        assertEquals("Show next 200", more.more!!.action)
        assertEquals("$.products", more.node.path)
        assertTrue(rows.indexOf(more) == rows.lastIndex, "after the last item read")
        val lines = json.formatted.lines().map { it.trim() }
        val at = lines.indexOf("… 200 shown · 250 more")
        assertTrue(at > 0, json.formatted.takeLast(200))
        assertEquals("]", lines[at + 1])
        assertFalse("__dta" in json.formatted)
        assertEquals(listOf("products: 200 of 450 read"), json.cutNotes(json.root!!))
    }

    /**
     * D-411: after one list was read to its end the line above Formatted spoke of the next cut one (a list that came with the
     * page) with the same counts and no name, and read like a line that stayed.
     */
    @Test
    fun `the line above Formatted names its list`() {
        val m = state(cutApi()); m.load()
        assertEquals("products: 200 shown · 250 more ·", m.state.json!!.mores.single().above)
        val view = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/json/JsonView.kt").readText()
        assertTrue("bind(m, m.above)" in view)
    }

    @Test
    fun `reading on appends the next page until the list is whole`() {
        val m = state(cutApi()); m.load()
        val before = m.state.json!!
        m.readMore(before.treeRows().single { it.more != null }.more!!.id)
        val second = m.state.json!!
        assertTrue(m.state.continues)
        second.adopt(before)
        assertEquals("400 shown · 50 more", second.treeRows().single { it.more != null }.more!!.text)
        assertTrue(second.treeRows().any { it.node.path == "$.products[399].id" }, "the new items open as the ones before them")
        m.readMore(second.treeRows().single { it.more != null }.more!!.id)
        val whole = m.state.json!!
        assertTrue(whole.treeRows().none { it.more != null })
        assertEquals(450, whole.root!!.children.single().children.size)
        assertFalse("more" in whole.formatted)
    }

    // The app's current values always win: a refresh after pages were read starts from what the app answers now.
    @Test
    fun `refresh after a page was read shows the app's current values`() {
        val a = cutApi(); val m = state(a); m.load()
        m.readMore(m.state.json!!.treeRows().single { it.more != null }.more!!.id)
        val part = a.parts.getValue("vm1")
        a.parts["vm1"] = part.copy(children = part.children.map { p -> p.copy(value = JsonArray((p.value as JsonArray).map { JsonObject(it.jsonObject + ("v" to JsonPrimitive("changed"))) })) })
        m.load()
        assertTrue("changed" in m.state.json!!.formatted)
        assertEquals("200 shown · 250 more", m.state.json!!.treeRows().single { it.more != null }.more!!.text)
    }

    @Test
    fun `a page that cannot be read says why and can be tried again`() {
        val a = cutApi(); val m = state(a); m.load()
        val id = m.state.json!!.treeRows().single { it.more != null }.more!!.id
        a.failure = IllegalStateException("the app is gone")
        m.readMore(id)
        val more = m.state.json!!.treeRows().single { it.more != null }.more!!
        assertEquals("Not read: the app is gone", more.text)
        assertEquals("Not read: the app is gone ·", more.before)
        // D-401: the Graph's row is the reason and the way to try again (the contract's wording).
        val card = m.state.json!!.let { json -> json.expandAllCards(); json.graph().card("$.products")!! }
        assertEquals("Not read: the app is gone · Try again", card.rows.last().text)
        assertEquals(" · Try again", card.rows.last().tail)
        assertEquals("Try again", more.action)
    }

    @Test
    fun `a field of a property that cannot be set whole is set when the app takes it`() {
        val a = api()
        a.parts["vm1"] = FakeRuntimeApi.placesPart(editable = false)
        val m = state(a); m.load()
        assertNull(m.whyNotEditable("$.state.query"))
        a.parts["vm1"] = FakeRuntimeApi.placesPart().let { p -> p.copy(children = p.children.map { it.copy(settable = listOf("state.query")) }) }
        m.load()
        assertNull(m.whyNotEditable("$.state.query"))
        assertTrue(m.whyNotEditable("$.state.searching")!!.startsWith("This field cannot be set"))
    }

    // The app lists its ViewModels in the order it finds them in memory, which changes: the screen's order does not.
    @Test
    fun `the list keeps its order whatever order the app answers in`() {
        val a = api()
        a.list = ViewModelList(a.list.viewModels + vm("vm9", "io.example.PlacesViewModel", "back stack entry places") + vm("vm0", "io.example.AlphaViewModel", "back stack entry places"))
        fun shown() = ViewModelListModel(a, "Weather").also { it.load() }.state.let { st -> (st.groups + st.frameworkGroups).map { g -> g.title to g.items.map { it.id } } }
        val first = shown()
        a.list = ViewModelList(a.list.viewModels.reversed())
        assertEquals(first, shown())
        assertEquals(listOf("vm0", "vm1", "vm9", "vm6"), first.first { it.first == "back stack entry places" }.second)
    }

    // A read again (Refresh, after Save) keeps what the person opened and closed; what is new opens as on a first read.
    @Test
    fun `a read again keeps the open and closed nodes`() {
        val a = api(); val m = state(a); m.load()
        val first = m.state.json!!
        first.toggle("$.state.results")
        m.set("$.state.query", "bergen")
        val second = m.state.json!!
        assertTrue(m.state.continues && m.state.reread, "the view takes the new read over")
        second.adoptReread(first)
        val rows = second.treeRows()
        assertFalse(rows.single { it.node.path == "$.state.results" }.expanded)
        assertTrue(rows.single { it.node.path == "$.state" }.expanded)
        a.parts["vm1"] = a.parts.getValue("vm1").let { p -> p.copy(children = p.children + PropertyInfo("extra", "field", "M", kotlinx.serialization.json.buildJsonObject { put("x", JsonPrimitive(1)) }, false, name = "extra")) }
        m.load()
        val third = m.state.json!!
        third.adoptReread(second)
        assertTrue(third.treeRows().single { it.node.path == "$.extra" }.expanded)
        assertFalse(third.treeRows().single { it.node.path == "$.state.results" }.expanded)
    }

    @Test
    fun `a function is one by its marked place, a string that reads the same stays quoted`() {
        val a = api()
        val arrow = JsonPrimitive("→ function")
        a.parts["vm1"] = FakeRuntimeApi.placesPart().copy(children = listOf(
            PropertyInfo("state", "stateflow", "State", JsonObject(mapOf("onPick" to arrow, "title" to arrow)), false, name = "state", nonValues = listOf(listOf("onPick"))),
            PropertyInfo("arrowText", "stateflow", "String", arrow, false, name = "arrowText"),
        ))
        val m = StateModel(a, "vm1", "Weather", utc, { 0 }); m.load()
        val (state, text) = m.state.json!!.root!!.children
        assertEquals(listOf(NodeKind.ELEMENT, NodeKind.STRING), state.children.map { it.kind })
        assertEquals(NodeKind.STRING, text.kind)
        assertEquals("{2} onPick → function · title \"→ function\"", m.state.json!!.summary(state))
    }

    @Test
    fun `Formatted reads a function unquoted and a string that reads the same quoted`() {
        val a = api()
        val arrow = JsonPrimitive("→ function")
        a.parts["vm1"] = FakeRuntimeApi.placesPart().copy(children = listOf(
            PropertyInfo("action", "stateflow", "Lambda", arrow, false, name = "action", nonValues = listOf(emptyList())),
            PropertyInfo("arrowText", "stateflow", "String", arrow, false, name = "arrowText"),
        ))
        val m = StateModel(a, "vm1", "Weather", utc, { 0 }); m.load()
        assertEquals("{\n  \"action\": → function,\n  \"arrowText\": \"→ function\"\n}", m.state.json!!.formatted)
    }
}
