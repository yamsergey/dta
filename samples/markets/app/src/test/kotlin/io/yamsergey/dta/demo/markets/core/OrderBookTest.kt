package io.yamsergey.dta.demo.markets.core

import kotlin.test.Test
import kotlin.test.assertEquals

class OrderBookTest {
  @Test fun `snapshot then updates change a level, add one and remove one`() {
    val book = OrderBook(depth = 3)
    book.snapshot(
      bids = listOf(Level(100.0, 1.0), Level(99.0, 2.0), Level(98.0, 3.0)),
      asks = listOf(Level(101.0, 1.0), Level(102.0, 2.0), Level(103.0, 3.0)),
    )
    book.update(bids = listOf(Level(99.0, 5.0), Level(100.0, 0.0), Level(97.5, 1.0)), asks = listOf(Level(100.5, 0.5)))
    assertEquals(listOf(Level(99.0, 5.0), Level(98.0, 3.0), Level(97.5, 1.0)), book.bids())
    assertEquals(listOf(Level(100.5, 0.5), Level(101.0, 1.0), Level(102.0, 2.0)), book.asks())
    assertEquals(1.5, book.spread()!!, 1e-9)
  }

  @Test fun `empty book has no spread`() {
    assertEquals(null, OrderBook(depth = 3).spread())
  }
}
