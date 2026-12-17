package io.yamsergey.dta.protocol.answers

import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 077 A1 (data-model "Overview statement"): what an answer left out, and the concrete parameters that get it. */
class OmittedTest {
    @Test
    fun `nothing left out gives no statement`() {
        assertNull(Omitted.of(emptyList()))
    }

    @Test
    fun `children are opened by node, and the statement names the id`() {
        val s = Omitted.of(listOf(OmittedItem.children(4211, 37)))!!
        assertEquals("children", s.omitted.single().kind)
        assertEquals(4211L, s.omitted.single().id)
        assertEquals(37, s.omitted.single().count)
        assertTrue("node=<id>" in s.how, s.how)
    }

    @Test
    fun `how names a concrete parameter for every kind present and always output`() {
        val s = Omitted.of(
            listOf(
                OmittedItem.items(180, "c:abc"),
                OmittedItem.gaps("ui-backed-off", "ui", 61),
                OmittedItem.value("3f2a9c/cart/items", 120),
            ),
        )!!
        assertTrue("cursor (next)" in s.how, s.how)
        assertTrue("kinds" in s.how && "timeline/gap" in s.how, s.how)
        assertTrue("by its part" in s.how, s.how)
        assertTrue("output=<file>" in s.how, s.how)
        val cli = Omitted.of(listOf(OmittedItem.children(7, 3)), Syntax.CLI)!!
        assertTrue("`dta layout --node <id>`" in cli.how && "--output <file>" in cli.how && "=" !in cli.how, cli.how)
    }

    @Test
    fun `how mentions only the kinds that are present`() {
        val s = Omitted.of(listOf(OmittedItem.items(5, "c:1")))!!
        assertTrue("node=" !in s.how && "part=" !in s.how, s.how)
    }

    @Test
    fun `the wire shape is omitted array and how, without nulls`() {
        val s = Omitted.of(listOf(OmittedItem.gaps("ui-backed-off", "ui", 61)))!!
        val json = Json.parseToJsonElement(DtaJson.encodeToString(Omitted.serializer(), s)).jsonObject
        val item = json["omitted"]!!.jsonArray.single().jsonObject
        assertEquals("gaps", item["kind"]!!.jsonPrimitive.content)
        assertEquals("ui-backed-off", item["cause"]!!.jsonPrimitive.content)
        assertEquals("ui", item["gapSource"]!!.jsonPrimitive.content)
        assertEquals(setOf("kind", "cause", "gapSource", "count"), item.keys)
        assertTrue(json["how"]!!.jsonPrimitive.content.isNotBlank())
    }
}
