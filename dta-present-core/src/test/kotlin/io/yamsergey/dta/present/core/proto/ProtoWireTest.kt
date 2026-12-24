package io.yamsergey.dta.present.core.proto

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Protobuf on the phone is shown by field numbers, without a schema (feature 081 R-proto): what the wire says, nothing more. */
class ProtoWireTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun `a varint is read with its raw, signed and zigzag meaning`() {
        val m = ProtoWire.parse(bytes(0x08, 0x96, 0x01))
        assertNull(m.problem)
        val f = m.fields.single()
        assertEquals(1, f.number)
        assertEquals(WireType.VARINT, f.type)
        assertEquals(150L, f.varint)
        assertEquals(75L, f.zigzag)
        assertEquals(-1L, ProtoWire.parse(bytes(0x08, 0x01)).fields.single().zigzag)
        assertEquals(-2L, ProtoWire.parse(bytes(0x08, 0x03)).fields.single().zigzag)
        // 10-byte varint: all bits set is -1 as a signed 64-bit value.
        val all = ProtoWire.parse(bytes(0x08, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x01)).fields.single()
        assertEquals(-1L, all.varint)
        assertEquals("18446744073709551615", all.unsigned)
    }

    @Test
    fun `fixed32 and fixed64 are little endian and can be read as floats`() {
        val f32 = ProtoWire.parse(bytes(0x15, 0x00, 0x00, 0x80, 0x3f)).fields.single()
        assertEquals(WireType.FIXED32, f32.type)
        assertEquals(0x3f800000L, f32.fixed)
        assertEquals(1.0f, f32.float)
        val f64 = ProtoWire.parse(bytes(0x19, 0, 0, 0, 0, 0, 0, 0xf0, 0x3f)).fields.single()
        assertEquals(WireType.FIXED64, f64.type)
        assertEquals(1.0, f64.double)
        assertEquals(3, f64.number)
    }

    @Test
    fun `length-delimited text is shown as text`() {
        val f = ProtoWire.parse(bytes(0x12, 0x07) + "testing".toByteArray()).fields.single()
        assertEquals(2, f.number)
        assertEquals(WireType.LENGTH_DELIMITED, f.type)
        assertEquals("testing", f.text)
        assertNull(f.nested, "plain text is not a message")
    }

    @Test
    fun `length-delimited bytes that parse as a message are shown as a nested guess`() {
        val f = ProtoWire.parse(bytes(0x1a, 0x03, 0x08, 0x96, 0x01)).fields.single()
        assertEquals(3, f.number)
        val nested = assertNotNull(f.nested)
        assertEquals(150L, nested.fields.single().varint)
        assertTrue(f.guessed, "a nested message is a guess: the wire cannot tell it from bytes")
    }

    @Test
    fun `bytes that are neither text nor a message stay bytes with their length`() {
        val f = ProtoWire.parse(bytes(0x0a, 0x03, 0xff, 0xfe, 0x00)).fields.single()
        assertNull(f.nested)
        assertNull(f.text)
        assertEquals(3, f.bytes!!.size)
    }

    @Test
    fun `repeated numbers keep their order`() {
        val m = ProtoWire.parse(bytes(0x08, 0x01, 0x08, 0x02, 0x10, 0x07))
        assertEquals(listOf(1 to 1L, 1 to 2L, 2 to 7L), m.fields.map { it.number to it.varint })
    }

    @Test
    fun `garbage is stated and what was read before it is kept`() {
        val bad = ProtoWire.parse(bytes(0xff, 0xff, 0xff))
        assertTrue(bad.fields.isEmpty())
        assertNotNull(bad.problem)
        assertTrue(bad.problem!!.contains("byte 0"), bad.problem)

        val partial = ProtoWire.parse(bytes(0x08, 0x01, 0x0a, 0x05, 0x61))
        assertEquals(1, partial.fields.size, "the field before the truncated one survives")
        assertTrue(partial.problem!!.contains("5") && partial.problem!!.contains("1"), partial.problem)

        assertNotNull(ProtoWire.parse(bytes(0x00, 0x01)).problem, "field number 0 is not protobuf")
        assertNotNull(ProtoWire.parse(bytes(0x0b)).problem, "groups are not read")
        assertNotNull(ProtoWire.parse(bytes(0x0f, 0x01)).problem, "wire type 7 does not exist")
    }

    @Test
    fun `an empty body is an empty message`() {
        val m = ProtoWire.parse(ByteArray(0))
        assertTrue(m.fields.isEmpty())
        assertNull(m.problem)
    }

    @Test
    fun `json keys are field numbers and repeated numbers become arrays`() {
        val json = ProtoWire.toJson(ProtoWire.parse(bytes(0x08, 0x96, 0x01, 0x08, 0x02, 0x12, 0x02) + "hi".toByteArray() + bytes(0x1a, 0x03, 0x08, 0x96, 0x01)))
        assertEquals(JsonArray(listOf(JsonPrimitive(150), JsonPrimitive(2))), json["1"])
        assertEquals(JsonPrimitive("hi"), json["2"])
        assertEquals(JsonObject(mapOf("1" to JsonPrimitive(150))), json["3"])
    }

    @Test
    fun `the note says what the view is`() {
        assertTrue(ProtoWire.NOTE.contains("field numbers"))
    }
}
