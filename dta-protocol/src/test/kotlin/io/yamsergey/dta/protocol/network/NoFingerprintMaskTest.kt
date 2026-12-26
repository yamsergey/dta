package io.yamsergey.dta.protocol.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A place that has no key shared with the computer (the sidecar's Share) masks without fingerprints. */
class NoFingerprintMaskTest {
    private val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJhbm4ifQ.c2lnbmF0dXJlc2lnbmF0dXJl"

    @Test
    fun `a mask says the length only, a JWT too, and the block leaves masking elsewhere as it was`() {
        Redactor.withoutFingerprints {
            val (headers, places) = Redactor.headers(listOf(Header("authorization", "Bearer $jwt")), "r")
            assertEquals("Bearer [redacted len=${jwt.length}]", headers.single().value)
            assertNull(places.single().fingerprint)
            assertNull(places.single().jwt)
            assertEquals("/a?token=[redacted len=3]", Redactor.url("/a?token=abc", "r").first)
        }
        assertEquals(true, " #" in Redactor.mask("abc"))
    }
}
