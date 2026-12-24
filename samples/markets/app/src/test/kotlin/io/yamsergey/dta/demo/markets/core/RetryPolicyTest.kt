package io.yamsergey.dta.demo.markets.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RetryPolicyTest {
  @Test fun `reconnect pauses grow and stop growing at 30 s`() {
    assertEquals(listOf(2000L, 4000L, 8000L, 16_000L, 30_000L, 30_000L), (1..6).map { RetryPolicy.reconnectDelayMs(it) })
  }

  @Test fun `429 waits as long as Retry-After says`() {
    assertEquals(10_000L, RetryPolicy.rateLimitDelayMs(10_000L, attempt = 1))
  }

  @Test fun `429 without Retry-After backs off`() {
    assertEquals(2_000L, RetryPolicy.rateLimitDelayMs(null, attempt = 1))
    assertEquals(4_000L, RetryPolicy.rateLimitDelayMs(null, attempt = 2))
  }

  @Test fun `Retry-After is kept between 1 s and 2 min`() {
    assertEquals(1_000L, RetryPolicy.rateLimitDelayMs(0L, attempt = 1))
    assertEquals(120_000L, RetryPolicy.rateLimitDelayMs(900_000L, attempt = 1))
  }

  @Test fun `429 retries by itself three times`() {
    assertTrue(RetryPolicy.retriesRateLimit(3))
    assertFalse(RetryPolicy.retriesRateLimit(4))
  }

  @Test fun `only rate limits and the exchange's rate limit text retry by themselves`() {
    assertTrue(RetryPolicy.isRateLimited(429, emptyList()))
    assertTrue(RetryPolicy.isRateLimited(200, listOf("EAPI:Rate limit exceeded")))
    assertTrue(RetryPolicy.isRateLimited(200, listOf("EGeneral:Too many requests")))
    assertFalse(RetryPolicy.isRateLimited(503, emptyList()))
    assertFalse(RetryPolicy.isRateLimited(200, listOf("EQuery:Unknown asset pair")))
  }

  @Test fun `countdown label`() {
    assertEquals("8 s", RetryPolicy.countdown(7_200L))
    assertEquals("1 s", RetryPolicy.countdown(100L))
    assertEquals("0 s", RetryPolicy.countdown(0L))
    assertNull(null)
  }
}
