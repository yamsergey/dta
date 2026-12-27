package io.yamsergey.dta.present.data

import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.ViewModelInfo
import io.yamsergey.dta.protocol.data.ViewModelPart
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D-270: a list or map the sidekick cut at 200 items is read on in pages; the tab keeps what it has read. */
class PagedValueTest {
    private fun items(from: Int, to: Int): JsonArray = JsonArray((from until to).map { i -> buildJsonObject { put("id", i) } })

    private fun products(read: Int = 200, total: Int = 500) = PropertyInfo(
        "products", "stateflow", "ArrayList", items(0, read), editable = false, note = "shown cut", name = "products",
        omitted = listOf(OmittedItem(OmittedItem.ITEMS, count = total - read, next = read.toString(), part = "67c4cd9/products", list = "products")),
        how = "runtime.viewmodel part=67c4cd9/products offset=$read limit=200 reads the next page of products (${total - read} left)",
    )

    private fun page(from: Int, to: Int, total: Int = 500, part: String = "67c4cd9/products") =
        ViewModelPart(part, "products", "ArrayList", "field", "[500]", value = items(from, to), offset = from, total = total)

    @Test
    fun `a list cut inside a page is offered too`() {
        val p = PagedValue.of(products())!!
        val inner = OmittedItem(OmittedItem.ITEMS, count = 10, next = "20", part = "67c4cd9/products/201/tags", list = "products.201.tags")
        p.begin(0); p.applied(0, page(200, 400).copy(omitted = listOf(OmittedItem.items(100, "400"), inner)))
        assertEquals(listOf(emptyList(), listOf("201", "tags")), p.cuts.map { it.segments })
        assertEquals(30, p.cuts[1].total)
        assertEquals("products[201].tags", p.cuts[1].label)
    }

    @Test
    fun `a property that was not cut has no paging`() {
        assertNull(PagedValue.of(PropertyInfo("selected", "stateflow", "String", JsonPrimitive("a"), false)))
    }

    @Test
    fun `a cut list states its real size and what was read`() {
        val p = PagedValue.of(products())!!
        val cut = p.cuts.single()
        assertEquals(emptyList(), cut.segments)
        assertEquals(500, cut.total)
        assertEquals(200, cut.read)
        assertEquals("300 more", cut.moreText)
        assertEquals("Show next 200", cut.actionText)
        assertEquals("products · 500 items, 200 read", p.countsLine("products"))
        assertEquals(500, p.rootSize)
    }

    @Test
    fun `reading on asks the next page by offset and limit`() {
        val p = PagedValue.of(products())!!
        val request = p.begin(0)
        assertEquals("67c4cd9/products", request.part)
        assertEquals(200, request.offset)
        assertEquals(200, request.limit)
        assertEquals("Reading items 200–399…", p.cuts.single().loadingText)
        assertTrue(p.cuts.single().loading)
    }

    @Test
    fun `a page is appended to what is shown, the last page is the remainder, and the row goes when all is read`() {
        val p = PagedValue.of(products())!!
        p.begin(0); p.applied(0, page(200, 400))
        assertEquals(400, p.value.jsonArray.size)
        assertEquals(399, p.value.jsonArray.last().jsonObject["id"]!!.jsonPrimitive.int)
        assertEquals("100 more", p.cuts.single().moreText)
        assertEquals("Show next 100", p.cuts.single().actionText)
        val request = p.begin(0)
        assertEquals(400, request.offset)
        assertEquals(100, request.limit)
        p.applied(0, page(400, 500))
        assertEquals(500, p.value.jsonArray.size)
        assertTrue(p.cuts.isEmpty())
        assertEquals("products · 500 items", p.countsLine("products"))
    }

    @Test
    fun `a failed read keeps the items, names the reason and can be tried again`() {
        val p = PagedValue.of(products())!!
        p.begin(0); p.failed(0, "the app did not answer in 10 s")
        val cut = p.cuts.single()
        assertEquals("the app did not answer in 10 s", cut.error)
        assertFalse(cut.loading)
        assertEquals(200, p.value.jsonArray.size)
        assertEquals("Not read: the app did not answer in 10 s", cut.errorText)
        assertEquals("Try again", cut.errorAction)
        p.begin(0)
        assertNull(p.cuts.single().error)
        assertTrue(p.cuts.single().loading)
    }

    @Test
    fun `a page that holds no item is an error, not an endless row`() {
        val p = PagedValue.of(products())!!
        p.begin(0); p.applied(0, page(200, 200))
        assertNotNull(p.cuts.single().error)
        assertEquals(200, p.value.jsonArray.size)
    }

    @Test
    fun `a list inside an item is read on at its own place`() {
        val value = JsonArray((0 until 5).map { i ->
            buildJsonObject { put("id", i); put("tags", if (i == 3) JsonArray((0 until 200).map { JsonPrimitive("t$it") }) else JsonArray(listOf(JsonPrimitive("x")))) }
        })
        val info = PropertyInfo(
            "products", "stateflow", "ArrayList", value, false, name = "products",
            omitted = listOf(OmittedItem(OmittedItem.ITEMS, count = 100, next = "200", part = "67c4cd9/products/3/tags", list = "products.3.tags")),
        )
        val p = PagedValue.of(info)!!
        val cut = p.cuts.single()
        assertEquals(listOf("3", "tags"), cut.segments)
        assertEquals(300, cut.total)
        assertEquals("products[3].tags", cut.label)
        assertEquals(5, p.rootSize)
        p.begin(0)
        p.applied(0, ViewModelPart("67c4cd9/products/3/tags", "tags", "ArrayList", "field", "[300]", value = JsonArray((200 until 300).map { JsonPrimitive("t$it") }), offset = 200, total = 300))
        val tags = p.value.jsonArray[3].jsonObject["tags"]!!.jsonArray
        assertEquals(300, tags.size)
        assertEquals("t299", tags.last().jsonPrimitive.content)
        assertTrue(p.cuts.isEmpty())
    }

    @Test
    fun `a map is read on by its entries`() {
        val obj = JsonObject((0 until 200).associate { "k$it" to JsonPrimitive(it) })
        val info = PropertyInfo("byId", "stateflow", "HashMap", obj, false, name = "byId",
            omitted = listOf(OmittedItem(OmittedItem.ITEMS, count = 50, next = "200", part = "vm/byId", list = "byId")))
        val p = PagedValue.of(info)!!
        p.begin(0)
        p.applied(0, ViewModelPart("vm/byId", "byId", "HashMap", "field", "{250}", value = JsonObject((200 until 250).associate { "k$it" to JsonPrimitive(it) }), offset = 200, total = 250))
        assertEquals(250, p.value.jsonObject.size)
        assertTrue(p.cuts.isEmpty())
    }

    @Test
    fun `the viewer text names what is shown of the whole`() {
        val p = PagedValue.of(products())!!
        assertEquals("200 of 500", p.asideText())
        assertEquals("Show next 200", p.asideAction())
        p.begin(0); p.applied(0, page(200, 400)); p.begin(0); p.applied(0, page(400, 500))
        assertNull(p.asideText())
    }

    @Test
    fun `rows use the real size in the table and the counts in the header`() {
        val vm = ViewModelInfo("67c4cd9", "com.example.shop.CatalogViewModel", properties = listOf(products()))
        val rows = PropertyRows(vm)
        assertTrue(rows.preview(0).startsWith("[500] "), rows.preview(0))
        assertTrue(rows.header(0).startsWith("products · 500 items, 200 read · stateflow · ArrayList"), rows.header(0))
        val paged = rows.paged(0)!!
        paged.begin(0); paged.applied(0, page(200, 400))
        assertTrue(rows.pretty(0).contains("\"id\": 399"))
        assertTrue(rows.header(0).startsWith("products · 500 items, 400 read"), rows.header(0))
    }

    // The sidekick's "shown cut" note is true only while something is cut: all read, the header does not say it.
    @Test
    fun `the shown cut note goes with the last page`() {
        val vm = ViewModelInfo("67c4cd9", "com.example.shop.CatalogViewModel", properties = listOf(products()))
        val rows = PropertyRows(vm)
        assertFalse(rows.header(0).contains("shown cut"), rows.header(0))
        val paged = rows.paged(0)!!
        paged.begin(0); paged.applied(0, page(200, 400)); paged.begin(0); paged.applied(0, page(400, 500))
        assertFalse(rows.header(0).contains("shown cut"), rows.header(0))
        assertTrue(rows.header(0).startsWith("products · 500 items · stateflow"), rows.header(0))
    }

    // D-292 (077l): a slow app is worded as a timeout (the mockup's "the app did not answer in 10 s"); only a lost connection says it cannot be reached.
    @Test
    fun `a timeout is worded as a timeout and a lost connection as one`() {
        val daemon = "Cannot reach DTA inside io.x: cannot reach sidekick at ws://127.0.0.1:49513/ (request timed out) — restart the app and retry. Is the app running and built with DTA?"
        assertEquals("the app did not answer in 10 s", ReadReasons.of(daemon, seconds = 10))
        assertEquals("the app did not answer in 10 s", ReadReasons.of("No response to 'runtime_viewmodel' within PT10S — the app may be suspended; bring it to the foreground and retry", seconds = 10))
        assertEquals("the app did not answer in 10 s", ReadReasons.timeout(10))
        assertTrue(ReadReasons.of("io.x is not running on emulator-5554 — launch it first; DTA works only in apps built with DTA inside.", seconds = 3).startsWith("io.x is not running"))
        assertEquals("boom", ReadReasons.of("boom", seconds = 3))
        assertEquals("the read failed", ReadReasons.of(null, seconds = 3))
    }

    // D-293 (077l): the header holds the counts and no sidekick note; "200 read" comes first so it survives a narrow view.
    @Test
    fun `the header of a cut list holds no note of the sidekick`() {
        val vm = ViewModelInfo("67c4cd9", "com.example.shop.CatalogViewModel", properties = listOf(products()))
        val rows = PropertyRows(vm)
        assertEquals("products · 500 items, 200 read · stateflow · ArrayList · read-only", rows.header(0))
    }

    // D-296: what was read of a property goes with it across a reload of the ViewModels.
    @Test
    fun `a reload adopts the pages already read of the same property`() {
        val old = PropertyRows(ViewModelInfo("67c4cd9", "x.C", properties = listOf(products())))
        old.paged(0)!!.begin(0); old.paged(0)!!.failed(0, "the app did not answer in 10 s")
        val fresh = PropertyRows(ViewModelInfo("67c4cd9", "x.C", properties = listOf(products())))
        fresh.adopt(old)
        assertEquals("the app did not answer in 10 s", fresh.paged(0)!!.cuts.single().error)
        val other = PropertyRows(ViewModelInfo("zzz", "x.C", properties = listOf(products())))
        other.adopt(old)
        assertNull(other.paged(0)!!.cuts.single().error)
    }

    // D-300 V3: a map's cell shows one count, the true size, and follows the pages read.
    @Test
    fun `a map cell shows one count and grows with the pages read`() {
        val obj = JsonObject((0 until 200).associate { "k$it" to JsonPrimitive(it) })
        val info = PropertyInfo("byId", "stateflow", "HashMap", obj, false, name = "byId",
            omitted = listOf(OmittedItem(OmittedItem.ITEMS, count = 100, next = "200", part = "vm/byId", list = "byId")))
        val rows = PropertyRows(ViewModelInfo("vm", "x.C", properties = listOf(info)))
        assertTrue(rows.preview(0).startsWith("{300} k0 0 · k1 1"), rows.preview(0))
        rows.paged(0)!!.begin(0)
        rows.paged(0)!!.applied(0, ViewModelPart("vm/byId", "byId", "HashMap", "field", "{300}", value = JsonObject((200 until 300).associate { "k$it" to JsonPrimitive(it) }), offset = 200, total = 300))
        assertTrue(rows.preview(0).startsWith("{300} k0 0 · k1 1"), rows.preview(0))
        assertFalse("{200}" in rows.preview(0), rows.preview(0))
        assertEquals(1, Regex("""\{300}""").findAll(rows.preview(0)).count(), rows.preview(0))
    }

    // D-300 V2 / V4: the true size of every cut list, for the tree to show; the whole listing follows the pages read.
    @Test
    fun `totals name the true size of each cut list and the whole listing merges the pages read`() {
        val rows = PropertyRows(ViewModelInfo("67c4cd9", "x.C", properties = listOf(products())))
        assertEquals(listOf(emptyList<String>() to 500), rows.paged(0)!!.totals())
        assertEquals(listOf(listOf("products") to 500), rows.wholeTotals())
        rows.paged(0)!!.begin(0); rows.paged(0)!!.applied(0, page(200, 400))
        assertEquals(listOf(emptyList<String>() to 500), rows.paged(0)!!.totals())
        assertEquals(400, Json.parseToJsonElement(rows.whole()).jsonObject["products"]!!.jsonArray.size)
        rows.paged(0)!!.begin(0); rows.paged(0)!!.applied(0, page(400, 500))
        assertEquals(listOf(emptyList<String>() to 500), rows.paged(0)!!.totals())
        assertEquals(500, Json.parseToJsonElement(rows.whole()).jsonObject["products"]!!.jsonArray.size)
    }

    @Test
    fun `the one line of a state says the real size of a list cut inside it`() {
        val info = PropertyInfo(
            "state", "stateflow", "Shapes",
            buildJsonObject { put("title", "t"); put("groups", JsonArray(List(200) { JsonPrimitive(it) })) }, false, name = "state",
            omitted = listOf(OmittedItem(OmittedItem.ITEMS, count = 50, next = "200", part = "vm/state/groups", list = "state.groups")),
        )
        val rows = PropertyRows(ViewModelInfo("vm", "app.VM", properties = listOf(info)))
        assertEquals("{2} title \"t\" · groups [250]", rows.summary(0, 1000) { it.length })
    }

    @Test
    fun `several properties read as one value name each cut by its place in it`() {
        val p = PagedValue.of(products())!!
        val whole = JsonObject(mapOf("products" to p.value, "title" to JsonPrimitive("t")))
        val all = PagedValue.combined(whole, listOf("products" to p))!!
        assertEquals(listOf(listOf("products")), all.cuts.map { it.segments })
        assertEquals("products: 200 of 500", all.asideText())
        assertEquals("products", all.asideName(all.cuts[0]))
        // The property's own list alone needs no name.
        assertEquals("200 of 500", p.asideText())
        p.begin(0)
        assertTrue(PagedValue.combined(whole, listOf("products" to p))!!.cuts[0].loading)
        assertNull(PagedValue.combined(whole, emptyList()))
    }

    // Wherever more than one list can still be pending, the aside names the one it reads on.
    @Test
    fun `the aside names a list inside the value, and the root list once another is pending`() {
        val p = PagedValue.of(products())!!
        val inner = OmittedItem(OmittedItem.ITEMS, count = 10, next = "20", part = "67c4cd9/products/201/tags", list = "products.201.tags")
        p.begin(0); p.applied(0, page(200, 400).copy(omitted = listOf(OmittedItem.items(100, "400"), inner)))
        assertEquals("products: 400 of 500", p.asideText())
        p.begin(0); p.applied(0, page(400, 500))
        assertEquals("products[201].tags: 20 of 30", p.asideText())
        val all = PagedValue.combined(JsonObject(mapOf("products" to p.value)), listOf("products" to p))!!
        assertEquals("products[201].tags: 20 of 30", all.asideText())
    }

    @Test
    fun `a page read on keeps its functions at their places in the whole list`() {
        val p = PagedValue.of(products().copy(nonValues = listOf(listOf("1", "onPick"))))!!
        p.begin(0)
        p.applied(0, page(200, 400).copy(nonValues = listOf(listOf("3", "onPick"))))
        assertEquals(listOf(listOf("1", "onPick"), listOf("203", "onPick")), p.functions)
    }
}
