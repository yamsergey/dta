package io.yamsergey.dta.demo.markets.core

import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertEquals

class BookKeeperTest {
  private fun level(price: String, qty: String) = Level(price.toDouble(), qty.toDouble(), Level.sum(price, qty))
  private fun crc(vararg parts: String) = CRC32().apply { update(parts.joinToString("").toByteArray()) }.value

  private val bids = listOf(level("100.0", "0.00100000"), level("99.5", "2.00000000"))
  private val asks = listOf(level("101.0", "1.50000000"))
  /** Asks first, then bids, each price and quantity without the point and leading zeros. */
  private val good = crc("1010150000000", "1000100000", "995200000000")

  @Test fun `the checksum is Kraken's over asks then bids`() {
    val book = OrderBook().apply { snapshot(bids, asks) }
    assertEquals(good, book.checksum())
  }

  @Test fun `a book that misses updates is asked for again, once, and waits for its snapshot`() {
    val kept = BookKeeper()
    assertEquals(BookKeeper.Step.SHOW, kept.apply(true, bids, asks, good, now = 0))
    assertEquals(BookKeeper.Step.RESUBSCRIBE, kept.apply(false, listOf(level("99.0", "1.00000000")), emptyList(), 1L, now = 100), "not the server's book")
    assertEquals(BookKeeper.Step.IGNORE, kept.apply(false, emptyList(), emptyList(), 1L, now = 200))
    assertEquals(BookKeeper.Step.RESUBSCRIBE, kept.apply(false, emptyList(), emptyList(), 1L, now = 6_000), "no snapshot came")
    assertEquals(BookKeeper.Step.SHOW, kept.apply(true, bids, asks, good, now = 6_100))
    assertEquals(BookKeeper.Step.SHOW, kept.apply(false, emptyList(), emptyList(), good, now = 6_200))
  }

  @Test fun `a crossed book is asked for again even without a checksum`() {
    val kept = BookKeeper()
    kept.apply(true, bids, asks, null, now = 0)
    assertEquals(BookKeeper.Step.RESUBSCRIBE, kept.apply(false, listOf(level("102.0", "1.00000000")), emptyList(), null, now = 1))
  }

  @Test fun `a checksum that does not fit a snapshot is not believed afterwards`() {
    val kept = BookKeeper()
    kept.apply(true, bids, asks, good + 1, now = 0)
    assertEquals(BookKeeper.Step.SHOW, kept.apply(false, emptyList(), emptyList(), good + 1, now = 1))
  }

  @Test fun `an update before any snapshot is not a book`() {
    assertEquals(BookKeeper.Step.IGNORE, BookKeeper().apply(false, bids, asks, null, now = 0))
  }
}
