package io.yamsergey.dta.demo.markets.core

import java.util.TreeMap
import java.util.zip.CRC32

/** One price of the book; [sum] is its part of the checksum, from the numbers as the exchange wrote them. */
data class Level(val price: Double, val qty: Double, val sum: String = "") {
  companion object {
    /** Price and quantity without the point and leading zeros. */
    fun sum(price: String, qty: String) = price.replace(".", "").trimStart('0') + qty.replace(".", "").trimStart('0')
  }
}

/** The book of one pair, kept from a snapshot and its updates (a level with quantity 0 is gone). */
class OrderBook(private val depth: Int = 10) {
  private val bids = TreeMap<Double, Level>(compareByDescending { it })
  private val asks = TreeMap<Double, Level>()

  fun snapshot(bids: List<Level>, asks: List<Level>) {
    this.bids.clear(); this.asks.clear()
    update(bids, asks)
  }

  fun update(bids: List<Level>, asks: List<Level>) {
    apply(this.bids, bids)
    apply(this.asks, asks)
  }

  private fun apply(side: TreeMap<Double, Level>, levels: List<Level>) {
    levels.forEach { if (it.qty == 0.0) side.remove(it.price) else side[it.price] = it }
    while (side.size > depth) side.pollLastEntry()
  }

  fun bids(): List<Level> = bids.values.toList()
  fun asks(): List<Level> = asks.values.toList()

  /** A bid at or above the best ask: no market is so, the book has missed something. */
  fun crossed(): Boolean = spread()?.let { it <= 0 } == true

  /** Kraken's checksum of the top ten: CRC32 over the asks, then the bids. */
  fun checksum(): Long = CRC32().apply { update((asks.values.take(10) + bids.values.take(10)).joinToString("") { it.sum }.toByteArray()) }.value
  fun spread(): Double? = if (bids.isEmpty() || asks.isEmpty()) null else asks.firstKey() - bids.firstKey()
}

/**
 * A book kept true: an update that leaves it crossed, or not matching the exchange's checksum, means one was missed (the
 * stream paused or dropped messages), and a fresh snapshot is asked for. Updates until it comes are left out.
 */
class BookKeeper(val book: OrderBook = OrderBook(depth = 10)) {
  enum class Step { SHOW, IGNORE, RESUBSCRIBE }

  private var started = false
  private var askedAt: Long? = null
  /** False when a snapshot itself does not match: then the checksum is being made wrong here, and only a crossed book is told. */
  private var checked = true

  fun apply(snapshot: Boolean, bids: List<Level>, asks: List<Level>, checksum: Long?, now: Long): Step {
    if (snapshot) {
      book.snapshot(bids, asks)
      started = true
      askedAt = null
      checked = checksum == null || book.checksum() == checksum
      return Step.SHOW
    }
    val asked = askedAt
    if (asked != null) return if (now - asked > AGAIN_MS) { askedAt = now; Step.RESUBSCRIBE } else Step.IGNORE
    if (!started) return Step.IGNORE
    book.update(bids, asks)
    if (book.crossed() || (checked && checksum != null && book.checksum() != checksum)) {
      askedAt = now
      return Step.RESUBSCRIBE
    }
    return Step.SHOW
  }

  private companion object {
    const val AGAIN_MS = 5_000L
  }
}
