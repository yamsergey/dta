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

    @Test
    fun `a function reads as an arrow, never as a quoted string`() {
        val root = DataTrees.json("""{"onPick":"→ function","title":"→ functions"}""")!!
        val (pick, title) = root.children
        assertEquals("→ function", pick.value)
        assertEquals(NodeKind.ELEMENT, pick.kind)
        assertEquals("\"→ functions\"", title.value)
        assertEquals("{2} onPick → function · title \"→ functions\"", io.yamsergey.dta.present.data.ValueSummary.of(kotlinx.serialization.json.Json.parseToJsonElement(root.copyValue)))
    }
}
