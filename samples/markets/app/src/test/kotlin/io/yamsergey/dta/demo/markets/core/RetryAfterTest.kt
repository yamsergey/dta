package io.yamsergey.dta.demo.markets.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RetryAfterTest {
  private val now = 1_792_567_200_000L // Wed, 21 Oct 2026 07:20:00 GMT

  @Test fun `seconds`() {
    assertEquals(10_000L, RetryAfter.parse("10", now))
    assertEquals(0L, RetryAfter.parse("0", now))
    assertEquals(7_000L, RetryAfter.parse(" 7 ", now))
  }

  @Test fun `http date is relative to now and never negative`() {
    assertEquals(480_000L, RetryAfter.parse("Wed, 21 Oct 2026 07:28:00 GMT", now))
    assertEquals(0L, RetryAfter.parse("Wed, 21 Oct 2026 07:00:00 GMT", now))
  }

  @Test fun `missing or malformed is null`() {
    assertNull(RetryAfter.parse(null, now))
    assertNull(RetryAfter.parse("", now))
    assertNull(RetryAfter.parse("soon", now))
    assertNull(RetryAfter.parse("-5", now))
  }
}
