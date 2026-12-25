package io.yamsergey.dta.demo.markets.data

import android.content.Context
import androidx.lifecycle.ViewModel
import io.yamsergey.dta.demo.markets.core.Candle
import io.yamsergey.dta.demo.markets.core.Kraken
import io.yamsergey.dta.demo.markets.core.MarketPair
import io.yamsergey.dta.demo.markets.core.Range
import io.yamsergey.dta.demo.markets.core.Ticker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the price alert says when the live price crosses its level. */
data class AlertHit(val symbol: String, val level: Double, val price: Double)

/**
 * The state of the whole app, kept in one place: the public data of one exchange over HTTP (pairs, tickers, price history)
 * and over one WebSocket (live ticker, book, trades). Screens only read it.
 */
class MarketsModel(context: Context) : ViewModel() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  val prefs = Prefs(context.applicationContext)
  val net = Net { prefs.timeoutMs.value }
  val live = Live(net, scope)

  val pairs = Loader(net, scope, { prefs.timeoutMs.value }, Kraken::parsePairs)
  val tickers = Loader(net, scope, { prefs.timeoutMs.value }, Kraken::parseTickers)
  val chart = Loader(net, scope, { prefs.timeoutMs.value }, Kraken::parseCandles, Kraken::partialCandles)

  /** Hourly closes of the last day for the small charts of the list. */
  val sparks = MutableStateFlow<Map<String, List<Double>>>(emptyMap())

  val chartFor = MutableStateFlow<Pair<String, Range>?>(null)
  val openPair = MutableStateFlow<String?>(null)
  val alertHit = MutableStateFlow<AlertHit?>(null)

  private var started = false

  override fun onCleared() {
    scope.cancel()
  }

  fun start() {
    if (started) return
    started = true
    scope.launch {
      pairs.load("/0/public/AssetPairs?pair=$PAIR_QUERY")
      pairs.state.first { !it.running }
      val symbols = pairs.state.value.data?.map { it.symbol }?.sortedBy { DEFAULT_SYMBOLS.indexOf(it).let { i -> if (i < 0) 99 else i } } ?: DEFAULT_SYMBOLS
      live.start(symbols)
      refresh()
      loadSparks(pairs.state.value.data.orEmpty())
    }
    scope.launch { watchAlerts() }
    scope.launch {
      while (true) {
        delay(REFRESH_MS)
        if (!tickers.state.value.running) tickers.load("/0/public/Ticker?pair=$PAIR_QUERY")
      }
    }
  }

  /** Pairs again when the first call failed, then prices. Try again of the list. */
  fun refresh() {
    if (pairs.state.value.data == null && !pairs.state.value.running) pairs.retry()
    tickers.load("/0/public/Ticker?pair=$PAIR_QUERY")
  }

  private suspend fun loadSparks(list: List<MarketPair>) {
    for (pair in list) {
      val since = (Range.D1.sinceMs(System.currentTimeMillis())) / 1000
      val loader = Loader(net, scope, { prefs.timeoutMs.value }, Kraken::parseCandles)
      loader.load("/0/public/OHLC?pair=${pair.altname}&interval=60&since=$since")
      loader.state.first { !it.running && (it.data != null || it.error != null) }
      loader.state.value.data?.let { c -> sparks.update { it + (pair.symbol to c.map(Candle::close)) } }
      delay(SPARK_GAP_MS)
    }
  }

  fun open(symbol: String?) {
    openPair.value = symbol
    live.watch(symbol)
    if (symbol != null) loadChart(symbol, chartFor.value?.takeIf { it.first == symbol }?.second ?: Range.D1)
  }

  fun loadChart(symbol: String, range: Range) {
    val altname = pairs.state.value.data?.firstOrNull { it.symbol == symbol }?.altname
      ?: symbol.replace("/", "").replace("BTC", "XBT").replace("DOGE", "XDG")
    if (chartFor.value?.first != symbol) chart.clear()
    chartFor.value = symbol to range
    val since = range.sinceMs(System.currentTimeMillis()) / 1000
    chart.load("/0/public/OHLC?pair=$altname&interval=${range.intervalMinutes}&since=$since")
  }

  /** The exchange's tickers by symbol (the answer is keyed by the exchange's own names). */
  fun tickerFor(symbol: String, tickers: Map<String, Ticker>?, list: List<MarketPair>?): Ticker? {
    val key = list?.firstOrNull { it.symbol == symbol }?.key ?: return null
    return tickers?.get(key)
  }

  private suspend fun watchAlerts() {
    live.state.collect { s ->
      for ((symbol, level) in prefs.alerts.value) {
        val price = s.ticks[symbol]?.last ?: continue
        if (price >= level) {
          alertHit.value = AlertHit(symbol, level, price)
          prefs.setAlert(symbol, null) // an alert fires once
        }
      }
    }
  }

  companion object {
    const val PAIR_QUERY = "XBTUSD,ETHUSD,SOLUSD,XRPUSD,XDGUSD,ADAUSD,LTCUSD,DOTUSD,LINKUSD,AVAXUSD"
    val DEFAULT_SYMBOLS = listOf("BTC/USD", "ETH/USD", "SOL/USD", "XRP/USD", "DOGE/USD", "ADA/USD", "LTC/USD", "DOT/USD", "LINK/USD", "AVAX/USD")
    private const val REFRESH_MS = 30_000L
    private const val SPARK_GAP_MS = 600L
  }
}
