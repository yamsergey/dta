package io.yamsergey.dta.demo.markets.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KrakenParseTest {
  @Test fun `pairs`() {
    val json = """{"error":[],"result":{"XXBTZUSD":{"altname":"XBTUSD","wsname":"XBT/USD","base":"XXBT","quote":"ZUSD","status":"online"},
      "XETHZUSD":{"altname":"ETHUSD","wsname":"ETH/USD","base":"XETH","quote":"ZUSD","status":"online"},
      "XXDGZUSD":{"altname":"XDGUSD","wsname":"XDG/USD","base":"XXDG","quote":"ZUSD","status":"online"}}}"""
    val pairs = Kraken.parsePairs(json)
    assertEquals(listOf("BTC/USD", "ETH/USD", "DOGE/USD"), pairs.map { it.symbol })
    assertEquals("XBTUSD", pairs[0].altname)
    assertEquals("XXBTZUSD", pairs[0].key)
    assertEquals("BTC", pairs[0].base)
  }

  @Test fun `tickers keyed by the exchange's own key`() {
    val json = """{"error":[],"result":{"XXBTZUSD":{"a":["97214.30000","1","1.000"],"b":["97214.20000","1","1.000"],"c":["97214.30000","0.015"],
      "v":["500.1","1842.6"],"p":["96000.1","96105.4"],"t":[1,2],"l":["94000.0","94210.5"],"h":["97000.0","97880.0"],"o":"94530.20000"}}}"""
    val t = Kraken.parseTickers(json)["XXBTZUSD"]
    assertNotNull(t)
    assertEquals(97214.30, t.last, 1e-6)
    assertEquals(94530.20, t.open, 1e-6)
    assertEquals(97880.0, t.high24h, 1e-6)
    assertEquals(94210.5, t.low24h, 1e-6)
    assertEquals(1842.6, t.volume24h, 1e-6)
    assertEquals(96105.4, t.vwap24h, 1e-6)
    assertTrue(t.changePct > 2.8 && t.changePct < 2.9)
  }

  @Test fun `candles`() {
    val json = """{"error":[],"result":{"XXBTZUSD":[[1700000000,"1.0","3.0","0.5","2.0","1.5","10","4"],[1700003600,"2.0","4.0","1.0","3.5","2.5","11","5"]],"last":1700003600}}"""
    val c = Kraken.parseCandles(json)
    assertEquals(listOf(1_700_000_000_000L, 1_700_003_600_000L), c.map { it.timeMs })
    assertEquals(listOf(2.0, 3.5), c.map { it.close })
  }

  @Test fun `an exchange error is reported with its text`() {
    val json = """{"error":["EAPI:Rate limit exceeded"],"result":{}}"""
    assertEquals(listOf("EAPI:Rate limit exceeded"), Kraken.errors(json))
    assertEquals(emptyList(), Kraken.errors("""{"error":[],"result":{}}"""))
  }

  @Test fun `websocket ticker`() {
    val msg = """{"channel":"ticker","type":"update","data":[{"symbol":"BTC/USD","bid":97214.2,"ask":97214.3,"last":97214.3,"volume":1842.6,"vwap":96105.4,"low":94210.5,"high":97880.0,"change":2684.1,"change_pct":2.84}]}"""
    val m = Kraken.parseSocket(msg)
    assertTrue(m is Kraken.Socket.Ticker)
    assertEquals("BTC/USD", m.symbol)
    assertEquals(97214.3, m.last, 1e-6)
    assertEquals(2.84, m.changePct, 1e-6)
  }

  @Test fun `websocket book`() {
    val msg = """{"channel":"book","type":"snapshot","data":[{"symbol":"BTC/USD","bids":[{"price":97214.2,"qty":0.412}],"asks":[{"price":97214.3,"qty":0.318}],"checksum":1,"timestamp":"2026-12-24T14:03:12.000Z"}]}"""
    val m = Kraken.parseSocket(msg)
    assertTrue(m is Kraken.Socket.Book)
    assertEquals(true, m.snapshot)
    assertEquals(listOf(Level(97214.2, 0.412, "972142412")), m.bids)
    assertEquals(listOf(Level(97214.3, 0.318, "972143318")), m.asks)
  }

  @Test fun `a book keeps the numbers as they were written and its checksum`() {
    val msg = """{"channel":"book","type":"update","data":[{"symbol":"BTC/USD","bids":[{"price":97214.0,"qty":0.00100000}],"asks":[],"checksum":3310070434}]}"""
    val m = Kraken.parseSocket(msg) as Kraken.Socket.Book
    assertEquals("972140100000", m.bids.single().sum)
    assertEquals(3310070434L, m.checksum)
  }

  @Test fun `websocket trades`() {
    val msg = """{"channel":"trade","type":"update","data":[{"symbol":"BTC/USD","side":"buy","price":97214.3,"qty":0.015,"ord_type":"market","trade_id":1,"timestamp":"2026-12-24T14:03:12.345678Z"},{"symbol":"BTC/USD","side":"sell","price":97213.8,"qty":0.0042,"ord_type":"limit","trade_id":2,"timestamp":"2026-12-24T14:03:11.100000Z"}]}"""
    val m = Kraken.parseSocket(msg)
    assertTrue(m is Kraken.Socket.Trades)
    assertEquals(2, m.trades.size)
    assertEquals(true, m.trades[0].buy)
    assertEquals(false, m.trades[1].buy)
    assertEquals(0.0042, m.trades[1].qty, 1e-9)
    assertTrue(m.trades[0].timeMs > m.trades[1].timeMs)
  }

  @Test fun `heartbeats and other channels are not data`() {
    assertEquals(Kraken.Socket.Other, Kraken.parseSocket("""{"channel":"heartbeat"}"""))
    assertEquals(Kraken.Socket.Other, Kraken.parseSocket("""{"method":"subscribe","success":true}"""))
    assertEquals(Kraken.Socket.Other, Kraken.parseSocket("not json"))
  }

  @Test fun `subscribe messages`() {
    assertEquals(
      """{"method":"subscribe","params":{"channel":"ticker","symbol":["BTC/USD","ETH/USD"]}}""",
      Kraken.subscribe("ticker", listOf("BTC/USD", "ETH/USD")),
    )
    assertEquals(
      """{"method":"subscribe","params":{"channel":"book","symbol":["BTC/USD"],"depth":10}}""",
      Kraken.subscribe("book", listOf("BTC/USD"), depth = 10),
    )
  }

  @Test fun `interval of a range`() {
    assertEquals(15, Range.D1.intervalMinutes)
    assertEquals(1440, Range.Y1.intervalMinutes)
    assertEquals(1_792_567_200_000L - 24 * 3_600_000L, Range.D1.sinceMs(1_792_567_200_000L))
  }

  @Test fun `candles of a body that has come in part`() {
    val part = """{"error":[],"result":{"XXBTZUSD":[[1700000000,"1.0","3.0","0.5","2.0","1.5","10","4"],[1700003600,"2.0","4.0","1.0","3.5","2.5","11","5"],[1700007200,"3.0","4.0","1.0","3."""
    val c = Kraken.partialCandles(part)
    assertEquals(listOf(2.0, 3.5), c.map { it.close })
    assertEquals(emptyList(), Kraken.partialCandles("""{"error":[],"res"""))
    // the whole body gives what parseCandles gives
    val full = """{"error":[],"result":{"XXBTZUSD":[[1700000000,"1.0","3.0","0.5","2.0","1.5","10","4"]],"last":1700000000}}"""
    assertEquals(Kraken.parseCandles(full), Kraken.partialCandles(full))
  }
}
