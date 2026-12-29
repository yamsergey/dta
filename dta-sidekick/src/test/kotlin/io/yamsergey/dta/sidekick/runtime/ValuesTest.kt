package io.yamsergey.dta.sidekick.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.flow.asStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ValuesTest {
    enum class Mode { LIGHT, DARK }
    data class Address(val city: String, val zip: Int)
    data class State(val items: Int, val coupon: String?, val loading: Boolean, val mode: Mode, val tags: List<String>, val address: Address)
    class Node(val name: String) { var next: Node? = null }

    private val state = State(2, null, false, Mode.LIGHT, listOf("a", "b"), Address("Oslo", 150))

    data class Query(val text: String, val page: Int?, val chart: Pair<String, Int>, val tags: List<String>, val inner: Address?)
    class Holder(val name: String)
    data class Wrapper(val holder: Holder, val label: String)

    @Test
    fun `the settable fields are the simple leaves reached through data classes`() {
        assertEquals(
            listOf("state.text", "state.page", "state.chart.first", "state.chart.second", "state.inner.city", "state.inner.zip"),
            Values.settableFields(Query("a", null, "x" to 1, listOf("t"), Address("Oslo", 1)), "state"),
        )
        assertEquals(listOf("state.label"), Values.settableFields(Wrapper(Holder("h"), "l"), "state"), "a plain class cannot be rebuilt")
        assertEquals(emptyList(), Values.settableFields(Query("a", 1, "x" to 1, emptyList(), null).tags, "state"), "a list item cannot be set")
        assertEquals(emptyList(), Values.settableFields("plain", "query"))
    }

    @Test
    fun `an opened part marks the fields that can be set`() {
        val q = Query("a", 2, "x" to 1, listOf("t"), Address("Oslo", 1))
        val settable = Values.settableFields(q, "state").toSet()
        val top = ValueParts.open(q, "vm/state", "state", 2, 0, 50, settable = settable, at = "state")
        assertEquals(mapOf("text" to true, "page" to true, "chart" to false, "tags" to false, "inner" to false), top.children.associate { it.name!! to it.editable })
        val chart = ValueParts.open(q.chart, "vm/state/chart", "chart", 2, 0, 50, settable = settable, at = "state.chart")
        assertEquals(listOf(true, true), chart.children.map { it.editable })
        val leaf = ValueParts.open(q.text, "vm/state/text", "text", 2, 0, 50, settable = settable, at = "state.text")
        assertTrue(leaf.editable)
    }

    data class Tagged(val id: Int, val tags: List<Int>)

    @Test
    fun `a page of a list names the lists it cut inside its items`() {
        val items = List(3) { Tagged(it, List(if (it == 1) 30 else 2) { n -> n }) }
        val part = ValueParts.open(items, "vm/items", "items", 8, 1, 2)
        val inner = part.omitted.single { it.part != null }
        assertEquals("vm/items/1/tags", inner.part)
        assertEquals("20", inner.next)
        assertEquals(10, inner.count)
    }

    @Test
    fun `a value DTA cannot set is not offered to be set - a function, a map, a plain object`() {
        val action: () -> Unit = {}
        for (v in listOf<Any?>(action, mapOf("a" to 1), Any())) assertFalse(Values.takesNewValue(v), "$v")
        for (v in listOf<Any?>(null, "a", 1, 2L, 1.5, 1.5f, true, Thread.State.NEW, listOf(1), setOf(1), Note("x"))) assertTrue(Values.takesNewValue(v), "$v")
    }

    data class Note(val text: String)

    @Test
    fun `a detailed page cuts inside its items as the first page of a property does`() {
        val items = List(3) { Tagged(it, List(if (it == 1) 30 else 2) { n -> n }) }
        val part = ValueParts.open(items, "vm/items", "items", 8, 1, 2, detailed = true)
        assertTrue(part.omitted.none { it.part != null }, "30 items are whole on the first page too: ${part.omitted}")
        assertEquals(30, part.value!!.jsonArray[0].jsonObject["tags"]!!.jsonArray.size)
        val long = ValueParts.open(listOf(List(230) { it }), "vm/lists", "lists", 8, 0, 2, detailed = true)
        assertEquals("200", long.omitted.single { it.part == "vm/lists/0" }.next)
        val notes = ValueParts.open(listOf(Note("n".repeat(500))), "vm/notes", "notes", 8, 0, 2, detailed = true)
        assertEquals(500, notes.value!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.length, "a text is whole, as on the first page")
    }

    @Test
    fun `data classes, enums, collections and nulls render as JSON`() {
        assertEquals(
            Json.parseToJsonElement("""{"items":2,"coupon":null,"loading":false,"mode":"LIGHT","tags":["a","b"],"address":{"city":"Oslo","zip":150}}"""),
            Values.render(state),
        )
        assertEquals(JsonPrimitive(3.5), Values.render(3.5))
        assertEquals(Json.parseToJsonElement("""{"k":1}"""), Values.render(mapOf("k" to 1)))
    }

    @Test
    fun `cycles and depth are cut, saying so`() {
        val a = Node("a").apply { next = Node("b").also { it.next = this } }
        val r = Values.render(a).jsonObject
        assertEquals(JsonPrimitive("a"), r["name"])
        assertTrue(r["next"]!!.jsonObject["next"].toString().contains("cycle"))
        val deep = Values.render(listOf(listOf(listOf(listOf(listOf(1))))), maxDepth = 3)
        assertTrue(deep.toString().contains("…"))
    }

    @Test
    fun `JSON converts to the current value's type and refuses what does not fit`() {
        assertEquals(5, Values.convert(Json.parseToJsonElement("5"), 1, Int::class.java))
        assertEquals(5L, Values.convert(Json.parseToJsonElement("5"), 1L, Long::class.java))
        assertEquals("x", Values.convert(Json.parseToJsonElement("\"x\""), null, String::class.java))
        assertEquals(Mode.DARK, Values.convert(Json.parseToJsonElement("\"DARK\""), Mode.LIGHT, Mode::class.java))
        assertEquals(null, Values.convert(Json.parseToJsonElement("null"), "y", String::class.java))
        assertEquals(listOf("x"), Values.convert(Json.parseToJsonElement("[\"x\"]"), listOf("a"), List::class.java))
        assertEquals(Address("Rome", 1), Values.convert(Json.parseToJsonElement("""{"city":"Rome","zip":1}"""), Address("Oslo", 150), Address::class.java))
        val e = assertFailsWith<IllegalArgumentException> { Values.convert(Json.parseToJsonElement("\"many\""), 1, Int::class.java) }
        assertEquals("expected an Int; got \"many\"", e.message)
    }

    @Test
    fun `constructor order comes from the data class's toString, not the runtime's field order`() {
        assertEquals(listOf("items", "coupon", "loading", "mode", "tags", "address"), Values.constructorFields(state).map { it.name })
    }

    @Test
    fun `a field deep in a data class is set by copying each level`() {
        val changed = Values.with(state, listOf("address", "city"), Json.parseToJsonElement("\"Rome\"")) as State
        assertEquals(state.copy(address = Address("Rome", 150)), changed)
        val coupon = Values.with(state, listOf("coupon"), Json.parseToJsonElement("\"SAVE10\"")) as State
        assertEquals("SAVE10", coupon.coupon)
        assertFailsWith<IllegalArgumentException> { Values.with(state, listOf("nope"), JsonPrimitive(1)) }
    }

    data class Point(val x: Int, val y: Int)
    class Repository(val api: Any = Any())

    @Test
    fun `a read-only StateFlow is seen as the MutableStateFlow it wraps (feature 033)`() {
        val mutable = kotlinx.coroutines.flow.MutableStateFlow(1)
        val readOnly = mutable.asStateFlow()
        assertTrue(readOnly !== mutable)
        assertTrue(Values.unwrapReadonly(readOnly) === mutable)
        assertTrue(Values.unwrapReadonly(mutable) === mutable)
        assertEquals("x", Values.unwrapReadonly("x"))
    }

    @Test
    fun `services are references, state is a value (feature 033)`() {
        assertTrue(Values.isReference(Repository()))
        assertTrue(Values.isReference(okhttp3.OkHttpClient()))
        listOf(null, 1, "s", Mode.DARK, Point(1, 2), listOf(1), mapOf("a" to 1), arrayOf(1), java.util.Date()).forEach {
            assertTrue(!Values.isReference(it), "$it")
        }
    }

    @Test
    fun `a value is whole up to the limits, and says when it was cut (030)`() {
        val (whole, none) = Values.renderChecked((1..Values.ITEMS).toList())
        assertEquals(Values.ITEMS, (whole as kotlinx.serialization.json.JsonArray).size)
        assertEquals(null, none)
        val (cutJson, cut) = Values.renderChecked((1..Values.ITEMS + 28).toList())
        assertEquals(Values.ITEMS, (cutJson as kotlinx.serialization.json.JsonArray).size)
        assertTrue("over ${Values.ITEMS} items" in cut!!, cut)
        data class Deep(val next: Deep?)
        val (_, deep) = Values.renderChecked(Deep(Deep(Deep(Deep(null)))), maxDepth = 2)
        assertTrue("nested deeper than 2" in deep!!, deep)
    }

    /** D-270: the cap of 200 items is a page; every cut list says where it is, how many it has and how many are left. */
    data class Order(val id: Int)
    data class Shop(val name: String, val products: List<Order>, val tags: Map<String, Int>)

    @Test
    fun `every cut list or map is named with its path, its total and what was shown`() {
        val shop = Shop("s", (1..500).map { Order(it) }, (1..250).associate { "k$it" to it })
        val r = Values.renderCut(shop)
        val lists = r.lists.associateBy { it.path.joinToString(".") }
        assertEquals(setOf("products", "tags"), lists.keys)
        assertEquals(500, lists.getValue("products").total)
        assertEquals(Values.ITEMS, lists.getValue("products").shown)
        assertEquals(250, lists.getValue("tags").total)
        assertTrue(r.note!!.contains("200"), r.note)
        val top = Values.renderCut((1..500).toList())
        assertEquals(listOf(emptyList<String>()), top.lists.map { it.path })
        assertEquals(emptyList(), Values.renderCut((1..Values.ITEMS).toList()).lists)
    }

    @Test
    fun `a cut is stated as omitted items with the part that reads on and the offset`() {
        val shop = Shop("s", (1..500).map { Order(it) }, emptyMap())
        val (omitted, how) = ValueParts.cutStatement("vm1", listOf("shop"), Values.renderCut(shop).lists)
        val one = omitted.single()
        assertEquals("items", one.kind)
        assertEquals(300, one.count)
        assertEquals("200", one.next)
        assertEquals("vm1/shop/products", one.part)
        assertEquals("runtime_viewmodel part=vm1/shop/products offset=200 limit=200 reads the next page of shop.products (300 left)", how)
        assertEquals(null, ValueParts.cutStatement("vm1", listOf("x"), emptyList()).second)
    }

    @Test
    fun `the note of a cut value says it is cut and what can be set, and leaves the count to omitted and how`() {
        assertEquals("shown cut: set a field inside it by path (products.field), not the whole value", ValueParts.cutNote("products", Values.renderCut(Shop("s", (1..500).map { Order(it) }, emptyMap()).products)))
        data class Deep(val next: Deep?)
        assertEquals(
            "shown cut (objects nested deeper than 2 levels show their class): set a field inside it by path (d.field), not the whole value",
            ValueParts.cutNote("d", Values.renderCut(Deep(Deep(Deep(Deep(null)))), maxDepth = 2)),
        )
        assertEquals(null, ValueParts.cutNote("small", Values.renderCut(listOf(1, 2, 3))))
    }

    // --- 077 D1 (R8): short forms and parts ---

    data class Item(val id: Int, val name: String, val tags: List<String>)
    data class Cart(val items: List<Item>, val coupon: String?, val total: Double)

    private fun cart(n: Int) = Cart((0 until n).map { Item(it, "item-$it", listOf("t$it-a", "t$it-b")) }, null, 12.5)

    @Test
    fun `short forms are one line of at most 120 characters`() {
        assertEquals(ValueParts.Short("hello", true), ValueParts.short("hello"))
        assertEquals(ValueParts.Short("42", true), ValueParts.short(42))
        assertEquals(ValueParts.Short("DARK", true), ValueParts.short(Mode.DARK))
        assertEquals(ValueParts.Short("null", false), ValueParts.short(null))
        assertEquals(ValueParts.Short("List<Item> (12)", false), ValueParts.short((0 until 12).map { Item(it, "n", emptyList()) }))
        assertEquals(ValueParts.Short("List (0)", false), ValueParts.short(emptyList<Item>()))
        assertEquals(ValueParts.Short("Map (3)", false), ValueParts.short(mapOf("a" to 1, "b" to 2, "c" to 3)))
        assertEquals(ValueParts.Short("int[] (3)", false), ValueParts.short(intArrayOf(1, 2, 3)))
        val c = ValueParts.short(cart(12))
        assertEquals(ValueParts.Short("Cart{items=List<Item> (12), coupon=null, total=12.5}", true), c)
        val long = ValueParts.short("x".repeat(500) + "\nsecond line")
        assertTrue(long.text.length <= 120 && '\n' !in long.text && long.text.endsWith("…"), long.text)
        val wide = ValueParts.short(Item(1, "n".repeat(300), (1..40).map { "t$it" }))
        assertTrue(wide.text.length <= 120 && '\n' !in wide.text, wide.text)
    }

    @Test
    fun `only values that have more are openable`() {
        assertTrue(!ValueParts.openable(5) && !ValueParts.openable("short") && !ValueParts.openable(null) && !ValueParts.openable(emptyList<Int>()))
        assertTrue(ValueParts.openable(listOf(1)) && ValueParts.openable(cart(1)) && ValueParts.openable("x".repeat(500)) && ValueParts.openable(mapOf(1 to 2)))
    }

    @Test
    fun `a part is found by path through lists, maps, objects and state holders`() {
        val root = mapOf("cart" to kotlinx.coroutines.flow.MutableStateFlow(cart(5)))
        assertEquals(Item(3, "item-3", listOf("t3-a", "t3-b")), ValueParts.resolve(root, listOf("cart", "items", "3")))
        assertEquals("t3-b", ValueParts.resolve(root, listOf("cart", "items", "3", "tags", "1")))
        assertEquals(12.5, ValueParts.resolve(root, listOf("cart", "total")))
        val e = assertFailsWith<InvalidParamsException> { ValueParts.resolve(root, listOf("cart", "items", "9")) }
        assertTrue("items" in e.message!! && "9" in e.message!!, e.message)
        assertFailsWith<InvalidParamsException> { ValueParts.resolve(root, listOf("cart", "nothing")) }
    }

    @Test
    fun `names with a slash are escaped in a part and read back`() {
        assertEquals("a%2Fb", ValueParts.segment("a/b"))
        assertEquals("a/b", ValueParts.unsegment("a%2Fb"))
        assertEquals("100%25", ValueParts.segment("100%"))
        assertEquals("100%", ValueParts.unsegment("100%25"))
        assertEquals("v1/a%2Fb/x", ValueParts.part("v1", listOf("a/b", "x")))
        assertEquals(listOf("v1", "a/b", "x"), ValueParts.split("v1/a%2Fb/x"))
    }

    @Test
    fun `a list opens a page by offset and limit, with its total and what is left`() {
        val node = ValueParts.open(cart(500).items, "v1/items", "items", depth = 2, offset = 100, limit = 50)
        assertEquals(500, node.total)
        assertEquals(100, node.offset)
        assertEquals(50, node.children.size)
        assertEquals("100", node.children.first().name)
        assertEquals("v1/items/100", node.children.first().part)
        assertTrue("item-100" in node.children.first().short!!, node.children.first().short)
        assertEquals(1, node.omitted.size)
        assertEquals(350, node.omitted.single().count)
        assertTrue("offset=150" in node.how!!, node.how)
        // D-290/D-305: the listing's file is cut at the same page, so it is not offered as the whole.
        assertTrue("whole" !in node.how!! && "<file>" !in node.how!!, node.how)
        // The page's value is the same elements, to the depth asked.
        assertEquals(50, (node.value as kotlinx.serialization.json.JsonArray).size)
    }

    @Test
    fun `the last page says nothing is left`() {
        val node = ValueParts.open(cart(500).items, "v1/items", "items", depth = 2, offset = 450, limit = 50)
        assertEquals(50, node.children.size)
        assertTrue(node.omitted.isEmpty() && node.how == null)
    }

    @Test
    fun `a text larger than the answer comes as a window with its whole length`() {
        val text = "lorem-".repeat(200_000)
        val node = ValueParts.open(text, "v1/text", "text", depth = 2, offset = 0, limit = ValueParts.TEXT_WINDOW)
        assertEquals(1_200_000, node.total)
        assertEquals(ValueParts.TEXT_WINDOW, (node.value as JsonPrimitive).content.length)
        assertEquals(1_200_000 - ValueParts.TEXT_WINDOW, node.omitted.single().count)
        assertEquals("v1/text", node.omitted.single().part)
        assertTrue("offset=${ValueParts.TEXT_WINDOW}" in node.how!!, node.how)
        assertTrue("whole" !in node.how!! && "<file>" !in node.how!!, node.how)
        val next = ValueParts.open(text, "v1/text", "text", depth = 2, offset = ValueParts.TEXT_WINDOW, limit = 12)
        assertEquals(text.substring(ValueParts.TEXT_WINDOW, ValueParts.TEXT_WINDOW + 12), (next.value as JsonPrimitive).content)
    }

    @Test
    fun `an object opens its fields, each deeper child with its own part, the value to the depth asked`() {
        val node = ValueParts.open(cart(3), "v1/cart", "cart", depth = 1, offset = 0, limit = 50)
        assertEquals(listOf("items", "coupon", "total"), node.children.map { it.name })
        assertEquals("v1/cart/items", node.children.first().part)
        assertEquals(null, node.children[1].part)
        // depth 1: the children as their short forms.
        assertEquals("List<Item> (3)", (node.value as kotlinx.serialization.json.JsonObject)["items"]!!.let { (it as JsonPrimitive).content })
        val deep = ValueParts.open(cart(3), "v1/cart", "cart", depth = 3, offset = 0, limit = 50)
        val items = (deep.value as kotlinx.serialization.json.JsonObject)["items"] as kotlinx.serialization.json.JsonArray
        assertEquals(3, items.size)
        assertEquals(JsonPrimitive("item-1"), (items[1] as kotlinx.serialization.json.JsonObject)["name"])
    }

    @Test
    fun `20 ViewModels with large state list within the overview budget (SC-002)`() {
        val vms = (1..20).map { cart(500) }
        val props = vms.flatMapIndexed { n, vm ->
            listOf("items" to vm.items, "coupon" to vm.coupon, "all" to vm, "text" to "x".repeat(1_000_000), "map" to (0 until 300).associate { "k$it" to it })
                .map { (name, v) -> ValueParts.concise("vm%02d".format(n), name, "field", v) }
        }
        val json = io.yamsergey.dta.protocol.rpc.DtaJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(io.yamsergey.dta.protocol.data.PropertyInfo.serializer()), props)
        assertTrue(json.length <= 32 * 1024, "${json.length} bytes")
        assertTrue(props.all { it.value == null && it.short!!.length <= 120 })
        assertTrue(props.first { it.name == "items" }.part == "vm00/items")
        assertEquals(null, props.first { it.name == "coupon" }.part)
    }

    /** A data class as ART reflects it: the fields come back in an order that is not the constructor's ("entries", "name"). */
    class Group(val entries: List<String>, val name: String) {
        fun copy(name: String, entries: List<String>) = Group(entries, name)
        override fun toString() = "Group(name=$name, entries=$entries)"
    }

    @Test
    fun `the first page and every later page order an object's keys alike, as the class declares them`() {
        val groups = (0 until 250).map { Group(listOf("e$it"), "g$it") }
        fun keys(json: kotlinx.serialization.json.JsonElement) = json.jsonArray.map { it.jsonObject.keys.toList() }.distinct()
        val first = keys(Values.renderCut(groups).json)
        val later = keys(ValueParts.open(groups, "vm/groups", "groups", 8, 200, 50, detailed = true).value!!)
        val agent = keys(ValueParts.open(groups, "vm/groups", "groups", 8, 200, 50).value!!)
        assertEquals(listOf(listOf("name", "entries")), first)
        assertEquals(first, later)
        assertEquals(first, agent)
        assertEquals(listOf("name", "entries"), ValueParts.open(groups[0], "vm/groups/0", "0", 2, 0, 50).children.map { it.name })
    }

    data class Shapes(val title: String, val onPick: () -> Unit)
    class Format(val pattern: String) : (Int) -> String { override fun invoke(i: Int) = pattern }
    private fun named() = Unit

    @Test
    fun `a function is not a quoted string of its class name`() {
        val captured = "x"
        for (f in listOf<Any>({}, { captured.length }, ::named, captured::isEmpty)) {
            assertEquals(JsonPrimitive("→ function"), Values.render(f), f.javaClass.name)
            assertEquals("→ function", ValueParts.short(f).text, f.javaClass.name)
            assertFalse(ValueParts.short(f).hasValues)
            assertFalse(ValueParts.openable(f))
        }
        val shapes = Shapes("t", { captured.length })
        assertEquals(JsonPrimitive("→ function"), Values.render(shapes).jsonObject["onPick"])
        assertEquals("Shapes{title=t, onPick=→ function}", ValueParts.short(shapes).text)
        val part = ValueParts.open(shapes, "vm/state", "state", 2, 0, 50)
        assertEquals("function", part.children.single { it.name == "onPick" }.type)
        // A class of the app that holds state and happens to be callable keeps its fields.
        assertEquals("p", Values.render(Format("p")).jsonObject["pattern"]!!.jsonPrimitive.content)
    }

    class Repo
    data class Wired(val title: String, val onPick: () -> Unit, val repo: Repo)

    @Test
    fun `the places of functions and references are told beside the value, for the mask`() {
        val wired = Wired("→ function", {}, Repo())
        assertEquals(listOf(listOf("onPick")), Values.renderCut(wired).nonValues)
        assertEquals(listOf(listOf("0", "onPick")), Values.renderCut(listOf(wired)).nonValues)
        assertEquals(listOf(emptyList<String>()), Values.renderCut({}).nonValues)
        // An opened part: its children are a line each (a function and a reference are no values).
        assertEquals(listOf(listOf("onPick"), listOf("repo")), ValueParts.open(wired, "vm/state", "state", 1, 0, 50).nonValues)
        // A page read on by offset: places are of the JSON, not of the app's list.
        assertEquals(listOf(listOf("0")), ValueParts.open(listOf("a", {}), "vm/list", "list", 1, 1, 50).nonValues)
        assertEquals(listOf(listOf("0", "onPick"), listOf("0", "repo")), ValueParts.open(listOf(wired), "vm/all", "all", 3, 0, 50).nonValues)
        assertEquals(null, ValueParts.open(listOf("→ function"), "vm/texts", "texts", 1, 0, 50).nonValues)
    }
}
