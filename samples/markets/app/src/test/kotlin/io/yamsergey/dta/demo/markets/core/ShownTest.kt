package io.yamsergey.dta.demo.markets.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ShownTest {
  @Test fun `the amount of today comes from the same change as its percent and arrow`() {
    val amount = PriceFormat.changeAmount(last = 110.0, changePct = 10.0)
    assertEquals(10.0, amount, 1e-9)
    assertEquals(-25.0, PriceFormat.changeAmount(last = 75.0, changePct = -25.0), 1e-9)
    assertEquals(0.0, PriceFormat.changeAmount(last = 0.0, changePct = -100.0), 1e-9)
  }

  @Test fun `a kept chart is named after the range it was loaded for`() {
    assertEquals(Range.Y1, Range.ofPath("/0/public/OHLC?pair=XBTUSD&interval=1440&since=1"))
    assertEquals(Range.H1, Range.ofPath("/0/public/OHLC?pair=XBTUSD&interval=1&since=1"))
    assertNull(Range.ofPath(null))
  }

  @Test fun `the card of a chart that did not load says which one is shown instead`() {
    assertEquals(
      "1W did not load. The request timed out. Showing the 1Y chart from 21:27.",
      Failure.chartDetail(Failure.Kind.TIMEOUT, null, "21:27", chosen = Range.W1, kept = Range.Y1),
    )
    assertEquals("The request timed out. Showing the chart from 21:27.", Failure.chartDetail(Failure.Kind.TIMEOUT, null, "21:27", chosen = Range.Y1, kept = Range.Y1))
    assertEquals("Service unavailable. Live price still updates.", Failure.chartDetail(Failure.Kind.HTTP, 503, null, chosen = Range.W1, kept = null))
  }

  @Test fun `every failure that keeps a chart says which chart and from when`() {
    assertEquals(
      "1W did not load. Server error. Live price still updates. Showing the 1D chart from 21:27.",
      Failure.chartDetail(Failure.Kind.HTTP, 500, "21:27", chosen = Range.W1, kept = Range.D1),
    )
    assertEquals("Server error. Live price still updates. Showing the chart from 21:27.", Failure.chartDetail(Failure.Kind.HTTP, 500, "21:27", chosen = Range.D1, kept = Range.D1))
  }

  @Test fun `the card that retries by itself names the kept chart too`() {
    assertEquals("1W did not load. Retrying by itself in 12 s. Showing the 1D chart from 21:27.", Failure.chartRetry("12 s", "21:27", chosen = Range.W1, kept = Range.D1))
    assertEquals("Retrying by itself in 12 s. Showing the chart from 21:27.", Failure.chartRetry("12 s", "21:27", chosen = Range.D1, kept = Range.D1))
    assertEquals("Retrying by itself in 12 s", Failure.chartRetry("12 s", null, chosen = Range.D1, kept = null))
    assertEquals("Retrying by itself in 12 s. Showing prices from 21:27.", Failure.retryDetail("12 s", "prices", "21:27"))
    assertEquals("Retrying by itself in 12 s", Failure.retryDetail("12 s", null, null))
  }
}
