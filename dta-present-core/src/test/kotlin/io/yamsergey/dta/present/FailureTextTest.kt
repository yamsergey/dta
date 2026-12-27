package io.yamsergey.dta.present

import kotlin.test.Test
import kotlin.test.assertEquals

class FailureTextTest {
    @Test
    fun `an exception without a message reads as words or its class, and one with a message stays`() {
        assertEquals("Connection closed by the server", FailureText.readable("java.io.EOFException: null"))
        assertEquals("java.io.IOException", FailureText.readable("java.io.IOException: null"))
        assertEquals("java.io.EOFException: \\n not found", FailureText.readable("java.io.EOFException: \\n not found"))
    }
}
