package io.yamsergey.dta.demo.markets.core

import java.util.TreeMap

data class Level(val price: Double, val qty: Double)

/** The book of one pair, kept from a snapshot and its updates (a level with quantity 0 is gone). */
class OrderBook(private val depth: Int = 10) {
  private val bids = TreeMap<Double, Double>(compareByDescending { it })
  private val asks = TreeMap<Double, Double>()

  fun snapshot(bids: List<Level>, asks: List<Level>) {
    this.bids.clear(); this.asks.clear()
    update(bids, asks)
  }

  fun update(bids: List<Level>, asks: List<Level>) {
    apply(this.bids, bids)
    apply(this.asks, asks)
  }

  private fun apply(side: TreeMap<Double, Double>, levels: List<Level>) {
    levels.forEach { if (it.qty == 0.0) side.remove(it.price) else side[it.price] = it.qty }
    while (side.size > depth) side.pollLastEntry()
  }

  fun bids(): List<Level> = bids.map { Level(it.key, it.value) }
  fun asks(): List<Level> = asks.map { Level(it.key, it.value) }
  fun spread(): Double? = if (bids.isEmpty() || asks.isEmpty()) null else asks.firstKey() - bids.firstKey()
}
