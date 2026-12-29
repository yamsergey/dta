package io.yamsergey.dta.present.data

import io.yamsergey.dta.protocol.data.ActivityInfo
import io.yamsergey.dta.protocol.data.MemoryState
import io.yamsergey.dta.protocol.data.NavDestinationInfo
import io.yamsergey.dta.protocol.data.NavEntryInfo
import io.yamsergey.dta.protocol.data.NavHostInfo
import io.yamsergey.dta.protocol.data.NavigationState
import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.RuntimeActivities
import io.yamsergey.dta.protocol.data.ViewModelInfo
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.data.ViewModelPart
import io.yamsergey.dta.protocol.answers.Omitted
import io.yamsergey.dta.protocol.answers.OmittedItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RuntimeTextTest {
    @Test
    fun `activities with state and focus`() {
        assertEquals(
            "pid 4242 app.process\n  MainActivity  resumed  task 12  focused  (a1)",
            RuntimeText.activities(RuntimeActivities(4242, "app.process", listOf(ActivityInfo("a1", "app.MainActivity", "resumed", 12, focused = true)))),
        )
    }

    @Test
    fun `a back stack top last, then the graph`() {
        val nav = NavigationState(
            listOf(
                NavHostInfo(
                    "c1", "navigation",
                    listOf(NavEntryInfo(route = "catalog"), NavEntryInfo(route = "product/{id}", arguments = mapOf("id" to "42"))),
                    NavDestinationInfo(navigator = "navigation", children = listOf(NavDestinationInfo("catalog", 1, navigator = "composable", start = true), NavDestinationInfo("product/{id}", 2, navigator = "composable", arguments = listOf("id")))),
                ),
            ),
        )
        assertEquals(
            """
            navigation c1
              back stack (top last)
                catalog
                product/{id}  id=42
              graph
                catalog  composable  (start)
                product/{id}  composable  args: id
            """.trimIndent(),
            RuntimeText.navigation(nav),
        )
    }

    @Test
    fun `view models list their properties, editable ones marked`() {
        val list = ViewModelList(
            listOf(
                ViewModelInfo(
                    "v1", "app.CartViewModel", "androidx.lifecycle.ViewModelProvider.DefaultKey:app.CartViewModel", "back stack entry cart",
                    listOf(
                        PropertyInfo("state", "stateflow", "CartState", Json.parseToJsonElement("""{"items":2,"coupon":null}"""), true),
                        PropertyInfo("label", "field", "String", JsonPrimitive("x"), false),
                    ),
                    listOf(PropertyInfo("step", "savedstate", "Integer", JsonPrimitive(1), true)),
                ),
            ),
        )
        assertEquals(
            """
            CartViewModel  v1  (back stack entry cart)
              ✎ state  stateflow  {"items":2,"coupon":null}
                label  field  "x"
              saved state
              ✎ step  1
            """.trimIndent(),
            RuntimeText.viewModels(list),
        )
    }

    @Test
    fun `memory in units`() {
        assertEquals(
            "Java heap 12.0 MB of 256.0 MB · native 4.0 MB · PSS 80.0 MB · 7 collections (35 ms)",
            RuntimeText.memory(MemoryState(12 * 1024 * 1024, 256L * 1024 * 1024, 0, 4 * 1024 * 1024, 0, 80 * 1024, 7, 35)),
        )
    }

    @Test
    fun `077 concise view models show the short form and the part to open`() {
        val list = ViewModelList(
            listOf(
                ViewModelInfo(
                    "v1", "app.CatalogViewModel", "vm-01", "activity Main",
                    listOf(
                        PropertyInfo("products", "stateflow", "ArrayList", null, false, name = "products", short = "List<Product> (500)", part = "v1/products"),
                        PropertyInfo("label", "field", "String", null, false, name = "label", short = "counter", hasValues = true),
                    ),
                ),
            ),
        )
        assertEquals(
            """
            CatalogViewModel  v1  (activity Main)
                products  stateflow  List<Product> (500)  [part v1/products]
                label  field  counter
            """.trimIndent(),
            RuntimeText.viewModels(list),
        )
    }

    @Test
    fun `077 an opened part lists its children and says what is left`() {
        val part = ViewModelPart(
            part = "v1/products", name = "products", type = "ArrayList", kind = "stateflow", short = "List<Product> (500)",
            children = listOf(PropertyInfo("products.100", "item", "Product", null, false, name = "100", short = "Product{id=100}", hasValues = true, part = "v1/products/100")),
            offset = 100, total = 500,
            omitted = listOf(OmittedItem.items(399, "200")), how = "next page: part=v1/products offset=200",
        )
        assertEquals(
            """
            v1/products  List<Product> (500)  items 100..100 of 500
              100  Product{id=100}  [part v1/products/100]
            399 more items; next page: part=v1/products offset=200
            """.trimIndent(),
            RuntimeText.viewModelPart(part),
        )
        val text = ViewModelPart(part = "v1/text", name = "text", type = "String", kind = "field", short = "lorem", value = JsonPrimitive("lorem-lorem"), offset = 0, total = 1_000_000,
            // As the app states a window: what is left after it.
            omitted = listOf(io.yamsergey.dta.protocol.answers.OmittedItem.value("v1/text", 999_989)), how = "next window: part=v1/text offset=11 limit=11")
        assertEquals("v1/text  \"lorem\"  characters 0..10 of 1000000\n\"lorem-lorem\"\n999989 more characters; next window: part=v1/text offset=11 limit=11", RuntimeText.viewModelPart(text))
    }

    /** D-270: a property whose list shows only its first page says how many are left and how to read on, in the terminal too. */
    @Test
    fun `a property with a cut list says what is left and how to read on`() {
        val omitted = listOf(io.yamsergey.dta.protocol.answers.OmittedItem(io.yamsergey.dta.protocol.answers.OmittedItem.ITEMS, count = 300, next = "200", part = "vm1/products", list = "products"))
        val how = "runtime.viewmodel part=vm1/products offset=200 limit=200 reads the next page of products (300 left)"
        val text = RuntimeText.viewModels(
            io.yamsergey.dta.protocol.data.ViewModelList(listOf(io.yamsergey.dta.protocol.data.ViewModelInfo(
                "vm1", "app.ShopViewModel", properties = listOf(io.yamsergey.dta.protocol.data.PropertyInfo("products", "field", "List", kotlinx.serialization.json.JsonArray(emptyList()), false, omitted = omitted, how = how)),
            ))),
        )
        assertTrue("300 more items of products: $how" in text, text)
    }

    // D-300 V7: the plugin says it in its words, never the agents' how text.
    @Test
    fun `the plugin's ViewModel summary says counts, not how to read on`() {
        val omitted = listOf(io.yamsergey.dta.protocol.answers.OmittedItem(io.yamsergey.dta.protocol.answers.OmittedItem.ITEMS, count = 300, next = "200", part = "vm1/products", list = "products"))
        val list = io.yamsergey.dta.protocol.data.ViewModelList(listOf(io.yamsergey.dta.protocol.data.ViewModelInfo(
            "vm1", "app.ShopViewModel", properties = listOf(io.yamsergey.dta.protocol.data.PropertyInfo("products", "field", "List", kotlinx.serialization.json.JsonArray(emptyList()), false, omitted = omitted, how = "runtime.viewmodel part=vm1/products offset=200 limit=200 reads the next page")))))
        val text = RuntimeText.viewModels(list, forPlugin = true)
        assertTrue("products: 500 items, 200 read" in text, text)
        kotlin.test.assertFalse("runtime.viewmodel" in text || "offset" in text || "how" in text, text)
    }

    // D-303: the plugin's summary follows the pages read.
    @Test
    fun `the plugin's ViewModel summary follows the pages read`() {
        val omitted = listOf(io.yamsergey.dta.protocol.answers.OmittedItem(io.yamsergey.dta.protocol.answers.OmittedItem.ITEMS, count = 300, next = "200", part = "vm1/products", list = "products"))
        val info = io.yamsergey.dta.protocol.data.PropertyInfo("products", "field", "List", kotlinx.serialization.json.JsonArray((0 until 200).map { kotlinx.serialization.json.JsonPrimitive(it) }), false, omitted = omitted)
        val list = io.yamsergey.dta.protocol.data.ViewModelList(listOf(io.yamsergey.dta.protocol.data.ViewModelInfo("vm1", "app.ShopViewModel", properties = listOf(info))))
        val paged = PagedValue.of(info)!!
        fun page(from: Int, to: Int) = ViewModelPart("vm1/products", "products", "List", "field", "[500]", value = kotlinx.serialization.json.JsonArray((from until to).map { kotlinx.serialization.json.JsonPrimitive(it) }), offset = from, total = 500)
        paged.begin(0); paged.applied(0, page(200, 400))
        val partly = RuntimeText.viewModels(list, forPlugin = true) { _, _ -> paged }
        assertTrue("products: 500 items, 400 read" in partly, partly)
        paged.begin(0); paged.applied(0, page(400, 500))
        val whole = RuntimeText.viewModels(list, forPlugin = true) { _, _ -> paged }
        assertTrue("products: 500 items" in whole, whole)
        kotlin.test.assertFalse("read" in whole, whole)
    }

    /** 250 groups, the first 200 listed: a value far over what a summary holds, its cut list inside an object. */
    private fun shapes(): io.yamsergey.dta.protocol.data.PropertyInfo {
        val groups = kotlinx.serialization.json.JsonArray((0 until 200).map { i -> kotlinx.serialization.json.JsonObject(mapOf("name" to kotlinx.serialization.json.JsonPrimitive("group-$i-" + "x".repeat(40)))) })
        val value = kotlinx.serialization.json.JsonObject(mapOf("title" to kotlinx.serialization.json.JsonPrimitive("shapes"), "groups" to groups))
        val omitted = listOf(io.yamsergey.dta.protocol.answers.OmittedItem(io.yamsergey.dta.protocol.answers.OmittedItem.ITEMS, count = 50, next = "200", part = "vm1/state/groups", list = "state.groups"))
        return io.yamsergey.dta.protocol.data.PropertyInfo("state", "stateflow", "Shapes", value, false,
            note = "shown cut (objects nested deeper than 6 levels show their class): set a field inside it by path (state.field), not the whole value", omitted = omitted)
    }

    // Constitution X: the plugin's summary is bounded, and says what it shortened and every cut the value holds.
    @Test
    fun `the plugin's summary is bounded and states every cut it holds`() {
        val info = shapes()
        val list = io.yamsergey.dta.protocol.data.ViewModelList(listOf(io.yamsergey.dta.protocol.data.ViewModelInfo("vm1", "app.ShapesViewModel", properties = listOf(info))))
        val text = RuntimeText.viewModels(list, forPlugin = true)
        assertTrue(text.length < 3000, "${text.length}")
        assertTrue("state.groups: 250 items, 200 read" in text, text)
        assertTrue("objects nested deeper than 6 levels show their class" in text, text)
        assertTrue("shortened from ${info.value.toString().length} characters: open state of ShapesViewModel to see it" in text, text)
        assertTrue("groups [250]" in text, text)
        val paged = PagedValue.of(info)!!
        paged.begin(0)
        paged.applied(0, ViewModelPart("vm1/state/groups", "groups", "List", "field", "[250]",
            value = kotlinx.serialization.json.JsonArray((200 until 250).map { kotlinx.serialization.json.JsonPrimitive(it) }), offset = 200, total = 250))
        val whole = RuntimeText.viewModels(list, forPlugin = true) { _, _ -> paged }
        assertTrue("state.groups: 250 items" in whole, whole)
        kotlin.test.assertFalse("200 read" in whole, whole)
        // The command line prints the value itself.
        assertTrue(info.value.toString() in RuntimeText.viewModels(list))
    }

    @Test
    fun `a function is unquoted by its marked place, a string that reads the same stays quoted`() {
        val arrow = JsonPrimitive("→ function")
        val state = JsonObject(mapOf("onPick" to arrow, "title" to arrow))
        val vm = ViewModelInfo("v1", "com.x.Vm", properties = listOf(
            PropertyInfo("state", "stateflow", "State", state, false, nonValues = listOf(listOf("onPick"))),
            PropertyInfo("callback", "reference", "function", arrow, false),
            PropertyInfo("arrowText", "stateflow", "String", arrow, false),
        ))
        for (plugin in listOf(false, true)) {
            val text = RuntimeText.viewModels(ViewModelList(listOf(vm)), forPlugin = plugin)
            assertTrue("""{"onPick":→ function,"title":"→ function"}""" in text, text)
            assertTrue("callback  reference  → function" in text, text)
            assertTrue("arrowText  stateflow  \"→ function\"" in text, text)
        }
        val part = RuntimeText.viewModelPart(ViewModelPart("v1/state", "state", "State", "stateflow", "State{}", value = state, nonValues = listOf(listOf("onPick"))))
        assertTrue("""{"onPick":→ function,"title":"→ function"}""" in part, part)
    }

    /** The agent's mask is longer than the value it stands for: the range is counted on the value, as the total is. */
    @Test
    fun `a masked text's range and total count the same thing`() {
        val mask = JsonPrimitive("[redacted len=10 #0123456789ab]")
        val whole = ViewModelPart("v1/arrowText", "arrowText", "String", "stateflow", "masked", value = mask, offset = 0, total = 10)
        assertTrue("characters 0..9 of 10\n" in RuntimeText.viewModelPart(whole), RuntimeText.viewModelPart(whole))
        val window = whole.copy(value = JsonPrimitive("[redacted len=4 #0123456789ab]"), offset = 2, omitted = listOf(io.yamsergey.dta.protocol.answers.OmittedItem.value("v1/arrowText", 4)))
        assertTrue("characters 2..5 of 10\n" in RuntimeText.viewModelPart(window), RuntimeText.viewModelPart(window))
    }

    /** The header line follows the kind as the value under it does: a text is quoted in both, a function in neither. */
    @Test
    fun `an opened text's header quotes it`() {
        val arrow = JsonPrimitive("→ function")
        val text = ViewModelPart("v1/arrowText", "arrowText", "String", "stateflow", "→ function", value = arrow, offset = 0, total = 10)
        assertEquals("v1/arrowText  \"→ function\"  characters 0..9 of 10\n\"→ function\"", RuntimeText.viewModelPart(text))
        val function = ViewModelPart("v1/action", "action", "function", "stateflow", "→ function", note = "nothing inside to open")
        assertEquals("v1/action  → function\nnothing inside to open", RuntimeText.viewModelPart(function))
    }
}
