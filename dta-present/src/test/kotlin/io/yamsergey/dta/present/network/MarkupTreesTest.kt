package io.yamsergey.dta.present.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MarkupTreesTest {

    @Test
    fun `XML becomes elements with attributes and text, XPath-like paths`() {
        val root = MarkupTrees.xml("""<feed lang="en"><entry id="1"><title>One</title></entry><entry id="2"><title>Two</title></entry></feed>""")!!
        assertEquals(NodeKind.ELEMENT, root.kind)
        assertEquals("feed", root.key)
        assertEquals("/feed", root.path)
        assertEquals(listOf("@lang", "entry", "entry"), root.children.map { it.key })
        assertEquals("\"en\"", root.children[0].value)
        val second = root.children[2]
        assertEquals("/feed/entry[2]", second.path)
        assertEquals("/feed/entry[2]/@id", second.children[0].path)
        assertEquals("/feed/entry[2]/title", second.children[1].path)
        // An element with only text shows the text as its value.
        assertEquals("\"Two\"", second.children[1].value)
        assertEquals("<2>", second.summary)
        assertNull(MarkupTrees.xml("<!DOCTYPE a><a/>"))
    }

    @Test
    fun `a form becomes an object of its fields`() {
        val root = MarkupTrees.form("a=1&b=two+words&a=3")!!
        assertEquals(listOf("a", "b", "a"), root.children.map { it.key })
        assertEquals("\"two words\"", root.children[1].value)
        assertEquals("$.b", root.children[1].path)
    }

    @Test
    fun `broken XML is no tree`() {
        assertNull(MarkupTrees.xml("<a>"))
    }

    @Test
    fun `XML elements are cards too, attributes and text-only children are rows`() {
        val xml = MarkupTrees.xml("""<feed lang="en"><entry id="1"><title>One</title></entry></feed>""")!!
        val g = GraphLayout.layout(xml, GraphLayout.defaultExpanded(xml), { it.length * 7 }, GraphStyle())
        assertEquals(listOf("/feed", "/feed/entry"), g.cards.map { it.path })
        assertEquals("<feed>", g.card("/feed")!!.title)
        assertEquals(listOf("@id" to "\"1\"", "title" to "\"One\""), g.card("/feed/entry")!!.rows.map { it.key to it.text })
    }
}
