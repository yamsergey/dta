package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-290 (APP-VM-015): an agent's detailed ViewModel listing keeps at least one ViewModel, never tells it to add a filter it gave, and part pages join without a gap. */
class ViewModelPagingFitTest {
    private val pad = "p".repeat(100)

    /** One such ViewModel alone is over the detailed budget (200 products of 400 characters). */
    private val wide = "q".repeat(400)

    private lateinit var sidekick: FakeSidekick

    private val fake = FakeOperations().also { f ->
        sidekick = FakeSidekick { method, p ->
            when (method) {
                "runtime_viewmodels" -> Json.parseToJsonElement(
                    """{"viewModels":[${(1..5).joinToString(",") { v ->
                        """{"id":"vm$v","className":"app.CatalogViewModel","key":"vm-0$v","properties":[{"path":"products","name":"products","kind":"stateflow","type":"ArrayList","editable":false,
                            "value":[${(1..200).joinToString(",") { i -> """{"id":$i,"name":"$wide"}""" }}],
                            "omitted":[{"kind":"items","count":300,"next":"200","part":"vm$v/products","list":"products"}],"how":"x"}]}"""
                    }}]}""",
                )
                "runtime_viewmodel" -> if ((p["part"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "vm3") Json.parseToJsonElement(
                    """{"part":"vm3","name":"CatalogViewModel","type":"CatalogViewModel","kind":"viewmodel","short":"CatalogViewModel (1 properties)","children":[{"path":"products","kind":"stateflow","type":"ArrayList","editable":false,"name":"products",
                        "value":[${(1..200).joinToString(",") { i -> """{"id":$i,"name":"$wide"}""" }}],
                        "omitted":[{"kind":"items","count":300,"next":"200","part":"vm3/products","list":"products"}],"how":"app text"}]}""",
                ) else if ((p["part"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "vm2") Json.parseToJsonElement(
                    """{"part":"vm2","name":"CatalogViewModel","type":"CatalogViewModel","kind":"viewmodel","short":"CatalogViewModel (1 properties)","children":[{"path":"products","kind":"field","type":"List","value":[1],"editable":false,
                        "omitted":[{"kind":"items","count":300,"next":"200","part":"vm2/products","list":"products"}],"how":"app text"}]}""",
                ) else if ((p["part"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "vm5/groups") Json.parseToJsonElement(
                    """{"part":"vm5/groups","name":"groups","type":"ArrayList","kind":"field","short":"List<Group> (250)","offset":200,"total":250,
                        "children":[${(200 until 250).joinToString(",") { i -> """{"path":"groups.$i","kind":"item","type":"Group","editable":false,"name":"$i","short":"g"}""" }}],
                        "value":[${(200 until 250).joinToString(",") { i -> """{"entries":["a"]}""" }}],
                        "omitted":[{"kind":"items","count":10,"next":"20","part":"vm5/groups/220/entries","list":"groups.220.entries"}],"how":"app text"}""",
                ) else if ((p["part"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "vm4/text") Json.parseToJsonElement(
                    """{"part":"vm4/text","name":"text","type":"String","kind":"field","short":"text","offset":0,"total":5000,"value":"${"t".repeat(2000)}",
                        "omitted":[{"kind":"value","count":3000,"part":"vm4/text"}],
                        "how":"next window: part=vm4/text offset=2000 limit=2000"}""",
                ) else {
                    val offset = (p["offset"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toInt() ?: 0
                    Json.parseToJsonElement(
                        """{"part":"vm1/products","name":"products","type":"ArrayList","kind":"field","short":"List (500)","offset":$offset,"total":500,
                            "children":[${(offset until minOf(500, offset + 200)).joinToString(",") { i -> """{"path":"vm1.products.$i","kind":"item","type":"Product","editable":false,"name":"$i","short":"$pad","part":"vm1/products/$i"}""" }}],
                            "value":[${(offset until minOf(500, offset + 200)).joinToString(",") { i -> """{"id":$i,"name":"$pad"}""" }}],
                            "omitted":[{"kind":"items","count":${maxOf(0, 500 - offset - 200)},"next":"${offset + 200}"}],
                            "how":"next page: part=vm1/products offset=${offset + 200} limit=200"}""",
                    )
                }
                else -> error(method)
            }
        }
        f.sidekick = sidekick
    }
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(false))

    private fun call(op: String, kind: ClientKind, vararg p: Pair<String, Any>): JsonObject = runBlocking {
        dispatcher.dispatch(op, buildJsonObject { p.forEach { (k, v) -> if (v is Number) put(k, v) else put(k, v.toString()) } }, kind).result.jsonObject
    }

    @Test
    fun `a detailed listing whose first ViewModel alone is over the budget still gives that ViewModel, and does not ask for the filter it was given`() {
        val a = call("runtime.viewmodels", ClientKind.MCP, "form" to "detailed", "filter" to "CatalogViewModel")
        assertEquals(1, a["viewModels"]!!.jsonArray.size, "the first ViewModel stays; the rest is stated: ${a["omitted"]}")
        assertEquals(4, a["omitted"]!!.jsonArray.single().jsonObject["count"]!!.jsonPrimitive.content.toInt())
        val how = a["how"]!!.jsonPrimitive.content
        assertTrue("filter by a class name" !in how, "the filter is already given: $how")
        assertTrue("runtime_viewmodel part=<id>" in how && "narrow it" !in how, how)
        // Without a filter the advice to filter stays.
        assertTrue("filter by a class name" in call("runtime.viewmodels", ClientKind.MCP, "form" to "detailed")["how"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a part page cut for the budget is one statement, its lists are the same length, and the next page starts where this one ends`() {
        var offset = 200
        var seen = 0
        while (offset < 500) {
            val a = call("runtime.viewmodel", ClientKind.MCP, "part" to "vm1/products", "offset" to offset, "limit" to 200)
            val shown = a["children"]!!.jsonArray.size
            assertEquals(shown, a["value"]!!.jsonArray.size, "children and value are the same items at offset $offset: ${a["omitted"]} ${a["how"]}")
            val first = a["value"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content.toInt()
            assertEquals(offset, first, "this page starts where the last one ended: no gap, no repeat")
            seen += shown
            if (a["omitted"] == null) { assertEquals(500, offset + shown, "the last page ends at the total and says nothing is left"); break }
            val omitted = a["omitted"]!!.jsonArray.map { it.jsonObject }
            assertEquals(1, omitted.size, "one statement: $omitted")
            val next = omitted.single()["next"]!!.jsonPrimitive.content.toInt()
            assertEquals(offset + shown, next, "the cursor is the end of what is shown")
            assertEquals(500 - next, omitted.single()["count"]!!.jsonPrimitive.content.toInt())
            val how = a["how"]!!.jsonPrimitive.content
            assertTrue("offset=$next" in how && "offset=${offset + 200}" !in how.replace("offset=$next", ""), how)
            offset = next

        }
        assertEquals(300, seen, "the pages from 200 on join to the end, once")
    }

    @Test
    fun `an opened ViewModel tells how to read on its cut list in the syntax of the connection that asked`() {
        fun how(kind: ClientKind) = call("runtime.viewmodel", kind, "part" to "vm2", "form" to "detailed")["children"]!!.jsonArray[0].jsonObject["how"]!!.jsonPrimitive.content
        assertEquals("`dta runtime viewmodel vm2/products --offset 200 --limit 200` reads the next page of products (300 left)", how(ClientKind.CLI))
        assertEquals("runtime_viewmodel part=vm2/products offset=200 limit=200 reads the next page of products (300 left)", how(ClientKind.MCP))
    }

    /** Constitution X: a list cut inside an item of a page is named to whoever reads the page, with where to read on. */
    @Test
    fun `a list cut inside an item of a later page stays stated`() {
        for (kind in listOf(ClientKind.IDE, ClientKind.CLI, ClientKind.MCP)) {
            val a = call("runtime.viewmodel", kind, "part" to "vm5/groups", "offset" to 200, "limit" to 50)
            val omitted = a["omitted"]?.jsonArray?.map { it.jsonObject }.orEmpty()
            assertEquals(listOf("vm5/groups/220/entries"), omitted.mapNotNull { it["part"]?.jsonPrimitive?.content }, "$kind: $a".take(300))
            val how = a["how"]!!.jsonPrimitive.content
            assertTrue("vm5/groups/220/entries" in how && "app text" !in how, "$kind: $how")
        }
    }

    /** D-290: an opened ViewModel is asked detailed only when the call said so; its properties then come with their values and what is cut. */
    @Test
    fun `an opened ViewModel is read detailed when the call names the form, concise otherwise`() {
        call("runtime.viewmodel", ClientKind.MCP, "part" to "vm2", "form" to "detailed")
        assertEquals("detailed", sidekick.requests.last().second["form"]!!.jsonPrimitive.content)
        call("runtime.viewmodel", ClientKind.MCP, "part" to "vm2")
        assertEquals(null, sidekick.requests.last().second["form"], "no form named: the sidekick's own (concise) listing")
    }

    /** D-290: one property whose page of 200 items is over the budget is cut inside, with a statement and one cursor; never dropped whole. */
    @Test
    fun `a property whose page is over the budget is cut inside its list with one statement and one cursor, not dropped`() {
        val a = call("runtime.viewmodel", ClientKind.MCP, "part" to "vm3", "form" to "detailed")
        val child = a["children"]!!.jsonArray.singleOrNull()?.jsonObject ?: error("the property is not dropped: $a")
        val shown = child["value"]!!.jsonArray.size
        assertTrue(shown in 1..199, "some of the 200 items stay, not all, not none: $shown")
        assertTrue(a.toString().toByteArray().size <= io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET, "the answer is within the bound's budget: ${a.toString().length}")
        val omitted = child["omitted"]!!.jsonArray.map { it.jsonObject }.single { it["kind"]!!.jsonPrimitive.content == "items" }
        assertEquals(300 + 200 - shown, omitted["count"]!!.jsonPrimitive.content.toInt(), "the 300 the page's limit left and the ones cut here, once: $omitted")
        assertEquals(shown.toString(), omitted["next"]!!.jsonPrimitive.content, "one cursor: the next item not shown")
        val how = child["how"]!!.jsonPrimitive.content
        assertTrue("part=vm3/products offset=$shown" in how, how)
    }

    /**
     * D-305 / D-290: the file of the listing goes through the same page of 200 items (and a text is cut in it the same way), so a statement of how
     * to read an opened part on never offers it as the whole: only the next page or window, in the caller's words.
     */
    @Test
    fun `an opened part's how reads the next page or window on, and never offers the listing's file as the whole`() {
        for (kind in listOf(ClientKind.CLI, ClientKind.MCP)) {
            val list = call("runtime.viewmodel", kind, "part" to "vm1/products")["how"]!!.jsonPrimitive.content
            val text = call("runtime.viewmodel", kind, "part" to "vm4/text")["how"]!!.jsonPrimitive.content
            for (how in listOf(list, text)) assertTrue("for the whole listing" !in how && "for the whole value" !in how && "viewmodels" !in how, "$kind: $how")
            assertTrue((if (kind == ClientKind.CLI) "--offset " else "offset=") in list, "$kind: $list")
            assertTrue((if (kind == ClientKind.CLI) "`dta runtime viewmodel vm4/text --offset 2000`" else "runtime_viewmodel part=vm4/text offset=2000") in text, "$kind: $text")
        }
    }
}
