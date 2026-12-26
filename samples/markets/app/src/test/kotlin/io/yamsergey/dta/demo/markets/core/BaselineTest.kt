package io.yamsergey.dta.demo.markets.core

import io.yamsergey.dta.demo.markets.data.Baseline
import kotlin.test.Test
import kotlin.test.assertEquals

class BaselineTest {
  @Test fun `messages that come together are one, so the usual gap is not nothing`() {
    val baseline = Baseline()
    // Bursts of five, a burst every 200 ms: most gaps are 0 or 1 ms.
    repeat(30) { listOf(200L, 0L, 1L, 0L, 0L).forEach(baseline::add) }
    assertEquals(200L, baseline.usualMs)
  }
}
