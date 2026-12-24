package io.yamsergey.dta.protocol.wire

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class Base64Test {
    @Test
    fun `encodes like java util Base64 for every length and random bytes`() {
        val random = Random(42)
        for (length in 0..300) {
            val bytes = random.nextBytes(length)
            assertEquals(java.util.Base64.getEncoder().encodeToString(bytes), Base64.encode(bytes), "length $length")
        }
        val big = random.nextBytes(100_000)
        assertEquals(java.util.Base64.getEncoder().encodeToString(big), Base64.encode(big))
    }

    @Test
    fun `decodes what java util Base64 encodes`() {
        val random = Random(7)
        for (length in 0..300) {
            val bytes = random.nextBytes(length)
            assertContentEquals(bytes, Base64.decode(java.util.Base64.getEncoder().encodeToString(bytes)), "length $length")
        }
    }

    @Test
    fun `known vectors`() {
        assertEquals("", Base64.encode(ByteArray(0)))
        assertEquals("Zg==", Base64.encode("f".toByteArray()))
        assertEquals("Zm8=", Base64.encode("fo".toByteArray()))
        assertEquals("Zm9v", Base64.encode("foo".toByteArray()))
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebSocketHandshake.acceptKeyFor("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun `bad input is refused`() {
        assertFailsWith<IllegalArgumentException> { Base64.decode("abc") }
        assertFailsWith<IllegalArgumentException> { Base64.decode("ab!d") }
    }
}
