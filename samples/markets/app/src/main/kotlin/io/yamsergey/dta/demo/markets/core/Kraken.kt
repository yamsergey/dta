package io.yamsergey.dta.demo.markets.core

import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class MarketPair(val key: String, val altname: String, val symbol: String, val base: String, val quote: String)

data class Ticker(
  val last: Double, val open: Double, val high24h: Double, val low24h: Double, val volume24h: Double, val vwap24h: Double,
) {
  val changePct: Double get() = if (open == 0.0) 0.0 else (last - open) / open * 100
  val change: Double get() = last - open
}

data class Candle(val timeMs: Long, val open: Double, val high: Double, val low: Double, val close: Double, val volume: Double)

data class Trade(val buy: Boolean, val price: Double, val qty: Double, val timeMs: Long)

/** The chart ranges of the pair screen and the candle interval each one asks the exchange for. */
enum class Range(val label: String, val intervalMinutes: Int, private val spanMs: Long) {
  H1("1H", 1, 3_600_000L),
  D1("1D", 15, 86_400_000L),
  W1("1W", 60, 7 * 86_400_000L),
  M1("1M", 240, 30 * 86_400_000L),
  Y1("1Y", 1440, 365 * 86_400_000L);

  fun sinceMs(nowMs: Long): Long = nowMs - spanMs

  companion object {
    /** The range a candle request was made for. */
    fun ofPath(path: String?): Range? = path?.substringAfter("interval=", "")?.substringBefore('&')?.toIntOrNull()?.let { m -> entries.firstOrNull { it.intervalMinutes == m } }
  }
}

/** The exchange's public market data: REST under `/0/public` and WebSocket v2, as JSON. No account, no key. */
object Kraken {
  const val REST = "https://api.kraken.com"
  const val SOCKET = "wss://ws.kraken.com/v2"

  private val json = Json { ignoreUnknownKeys = true }

  sealed interface Socket {
    data class Ticker(
      val symbol: String, val last: Double, val bid: Double, val ask: Double, val changePct: Double,
      val high: Double, val low: Double, val volume: Double, val vwap: Double,
    ) : Socket
    data class Book(val symbol: String, val snapshot: Boolean, val bids: List<Level>, val asks: List<Level>, val checksum: Long? = null) : Socket
    data class Trades(val symbol: String, val trades: List<io.yamsergey.dta.demo.markets.core.Trade>) : Socket
    /** The answer to [ping]. */
    data class Pong(val id: Int) : Socket
    data object Other : Socket
  }

  private fun JsonElement?.num(): Double = (this as? JsonPrimitive)?.doubleOrNull ?: 0.0

  private fun displaySymbol(wsname: String): String = wsname.replace("XBT", "BTC").replace("XDG", "DOGE")

  fun errors(body: String): List<String> = try {
    json.parseToJsonElement(body).jsonObject["error"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
  } catch (_: Exception) {
    emptyList()
  }

  private fun result(body: String): JsonObject = json.parseToJsonElement(body).jsonObject["result"]?.jsonObject ?: JsonObject(emptyMap())

  fun parsePairs(body: String): List<MarketPair> = result(body).mapNotNull { (key, v) ->
    val o = v.jsonObject
    val ws = o["wsname"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
    if (o["status"]?.jsonPrimitive?.contentOrNull.let { it != null && it != "online" }) return@mapNotNull null
    val symbol = displaySymbol(ws)
    MarketPair(key, o["altname"]?.jsonPrimitive?.content ?: key, symbol, symbol.substringBefore('/'), symbol.substringAfter('/'))
  }

  fun parseTickers(body: String): Map<String, Ticker> = result(body).mapValues { (_, v) ->
    val o = v.jsonObject
    fun at(name: String, i: Int) = o[name]?.jsonArray?.getOrNull(i).num()
    Ticker(
      last = at("c", 0),
      open = (o["o"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0,
      high24h = at("h", 1), low24h = at("l", 1), volume24h = at("v", 1), vwap24h = at("p", 1),
    )
  }

  fun parseCandles(body: String): List<Candle> {
    val rows = result(body).values.firstOrNull { it is JsonArray }?.jsonArray ?: return emptyList()
    return rows.map { r ->
      val a = r.jsonArray
      fun d(i: Int) = (a[i] as JsonPrimitive).content.toDouble()
      Candle(a[0].jsonPrimitive.content.toLong() * 1000, d(1), d(2), d(3), d(4), d(6))
    }
  }

  private val candleRow = Regex("""\[(\d{9,}),"([\d.]+)","([\d.]+)","([\d.]+)","([\d.]+)","([\d.]+)","([\d.]+)","?\d+"?\]""")

  /** The complete candles in a body that has come in part (a slow answer draws as it arrives). */
  fun partialCandles(text: String): List<Candle> = candleRow.findAll(text).map { m ->
    val g = m.groupValues
    Candle(g[1].toLong() * 1000, g[2].toDouble(), g[3].toDouble(), g[4].toDouble(), g[5].toDouble(), g[7].toDouble())
  }.toList()

  fun parseSocket(text: String): Socket = try {
    val root = json.parseToJsonElement(text).jsonObject
    val first = root["data"]?.jsonArray?.firstOrNull()?.jsonObject
    if (root["method"]?.jsonPrimitive?.contentOrNull == "pong") root["req_id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.let { Socket.Pong(it) } ?: Socket.Other
    else if (first == null) Socket.Other else when (root["channel"]?.jsonPrimitive?.contentOrNull) {
      "ticker" -> Socket.Ticker(
        first["symbol"]!!.jsonPrimitive.content, first["last"].num(), first["bid"].num(), first["ask"].num(), first["change_pct"].num(),
        first["high"].num(), first["low"].num(), first["volume"].num(), first["vwap"].num(),
      )
      "book" -> {
        fun levels(name: String) = first[name]?.jsonArray?.map {
          val l = it.jsonObject
          Level(l["price"].num(), l["qty"].num(), Level.sum((l["price"] as? JsonPrimitive)?.content.orEmpty(), (l["qty"] as? JsonPrimitive)?.content.orEmpty()))
        }.orEmpty()
        Socket.Book(
          first["symbol"]!!.jsonPrimitive.content, root["type"]?.jsonPrimitive?.contentOrNull == "snapshot", levels("bids"), levels("asks"),
          (first["checksum"] as? JsonPrimitive)?.content?.toLongOrNull(),
        )
      }
      "trade" -> Socket.Trades(
        first["symbol"]!!.jsonPrimitive.content,
        root["data"]!!.jsonArray.map {
          val t = it.jsonObject
          Trade(
            t["side"]?.jsonPrimitive?.contentOrNull == "buy", t["price"].num(), t["qty"].num(),
            runCatching { Instant.parse(t["timestamp"]!!.jsonPrimitive.content).toEpochMilli() }.getOrDefault(0L),
          )
        },
      )
      else -> Socket.Other
    }
  } catch (_: Exception) {
    Socket.Other
  }

  fun ping(id: Int): String = """{"method":"ping","req_id":$id}"""

  fun subscribe(channel: String, symbols: List<String>, depth: Int? = null): String {
    val syms = symbols.joinToString(",") { "\"$it\"" }
    val d = depth?.let { ",\"depth\":$it" }.orEmpty()
    return """{"method":"subscribe","params":{"channel":"$channel","symbol":[$syms]$d}}"""
  }
}
