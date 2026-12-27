package io.yamsergey.dta.present.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DataTreesTest {

    @Test
    fun `JSON becomes a tree of kinds, previews, counts and paths`() {
        val root = DataTrees.json("""{"user":{"name":"Ann","age":31,"admin":false,"note":null},"items":[{"id":1},{"id":2}],"odd key":"x"}""")!!
        assertEquals(NodeKind.OBJECT, root.kind)
        assertEquals("$", root.path)
        assertEquals("{3}", root.summary)
        val user = root.children[0]
        assertEquals("user", user.key)
        assertEquals("$.user", user.path)
        assertEquals(listOf(NodeKind.STRING, NodeKind.NUMBER, NodeKind.BOOLEAN, NodeKind.NULL), user.children.map { it.kind })
        assertEquals(listOf("\"Ann\"", "31", "false", "null"), user.children.map { it.value })
        assertEquals("$.user.name", user.children[0].path)
        val items = root.children[1]
        assertEquals("[2]", items.summary)
        assertEquals("[1]", items.children[1].key)
        assertEquals("$.items[1].id", items.children[1].children[0].path)
        assertEquals("$[\"odd key\"]", root.children[2].path)
        assertEquals("x", root.children[2].copyValue)
        assertEquals("{\"id\":1}", items.children[0].copyValue)
    }

    @Test
    fun `long values are cut in the preview, never in the copied value`() {
        val long = "a".repeat(300)
        val node = DataTrees.json("""{"s":"$long"}""")!!.children.single()
        assertEquals(DataTrees.PREVIEW + 3, node.value!!.length) // quotes + ellipsis
        assertEquals(long, node.copyValue)
    }

    @Test
    fun `JSON Lines becomes one top-level node per line`() {
        val tree = DataTrees.jsonLines("{\"a\":1}\n{\"b\":{\"c\":true}}")!!
        assertEquals(NodeKind.ARRAY, tree.kind)
        assertEquals(listOf("[0]", "[1]"), tree.children.map { it.key })
        assertEquals("$[1].b.c", tree.children[1].children.single().children.single().path)
        assertEquals(null, DataTrees.jsonLines("nope"))
    }

    @Test
    fun `nothing to show for text that is not the format`() {
        assertNull(DataTrees.json("{oops"))
        assertNull(DataTrees.json("42"))
    }

    /** A function is one by its kind (the marked place), never by its text: an app string may read the same. */
    @Test
    fun `a function reads as an arrow, never as a quoted string`() {
        val text = """{"onPick":"→ function","title":"→ function","all":["→ function"]}"""
        val marks = listOf(listOf("onPick"), listOf("all", "0"))
        val (pick, title, all) = DataTrees.json(text, marks)!!.children
        assertEquals("→ function", pick.value)
        assertEquals(NodeKind.ELEMENT, pick.kind)
        assertEquals(NodeKind.ELEMENT, all.children.single().kind)
        assertEquals(NodeKind.STRING, title.kind)
        assertEquals("\"→ function\"", title.value)
        val value = kotlinx.serialization.json.Json.parseToJsonElement(text)
        assertEquals("{3} onPick → function · title \"→ function\" · all [1]", io.yamsergey.dta.present.data.ValueSummary.of(value, functions = marks))
    }

    @Test
    fun `a body's string that reads like a function is a string`() {
        val arrow = DataTrees.json("""["→ function"]""")!!.children.single()
        assertEquals(NodeKind.STRING, arrow.kind)
        assertEquals("\"→ function\"", arrow.value)
        assertEquals("[1] \"→ function\"", io.yamsergey.dta.present.data.ValueSummary.of(kotlinx.serialization.json.Json.parseToJsonElement("""["→ function"]""")))
    }
}
