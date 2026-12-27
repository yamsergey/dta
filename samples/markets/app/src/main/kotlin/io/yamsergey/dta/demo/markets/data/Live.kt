package io.yamsergey.dta.demo.markets.data

import android.util.Log
import io.yamsergey.dta.demo.markets.core.BookKeeper
import io.yamsergey.dta.demo.markets.core.Failure
import io.yamsergey.dta.demo.markets.core.Kraken
import io.yamsergey.dta.demo.markets.core.Level
import io.yamsergey.dta.demo.markets.core.NetLine
import io.yamsergey.dta.demo.markets.core.NetworkLine
import io.yamsergey.dta.demo.markets.core.Rate
import io.yamsergey.dta.demo.markets.core.RetryPolicy
import io.yamsergey.dta.demo.markets.core.Staleness
import io.yamsergey.dta.demo.markets.core.StreamEcho
import io.yamsergey.dta.demo.markets.core.Trade
import io.yamsergey.dta.demo.markets.core.UsualGap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

data class LiveTick(
  val last: Double, val changePct: Double, val high: Double, val low: Double, val volume: Double, val vwap: Double,
  val bid: Double, val ask: Double, val at: Long,
)

data class LiveBook(val bids: List<Level>, val asks: List<Level>, val spread: Double?, val at: Long)

enum class LiveStatus { CONNECTING, LIVE, RECONNECTING, OFFLINE }

data class LiveState(
  val status: LiveStatus = LiveStatus.CONNECTING,
  /** Close code of the last connection that ended: 1006 for a connection that dropped. */
  val closeCode: Int? = null,
  val attempt: Int = 0,
  val nextAt: Long? = null,
  val lastMessageAt: Long = 0,
  val ticks: Map<String, LiveTick> = emptyMap(),
  val book: Map<String, LiveBook> = emptyMap(),
  /** When a pair's book was last asked for again because it had missed updates. */
  val bookReloaded: Map<String, Long> = emptyMap(),
  val trades: Map<String, List<Trade>> = emptyMap(),
)

private const val PING_MS = 2_000L

/**
 * The one WebSocket of the app: tickers of every pair, the book and trades of the pair that is open. When it ends it
 * connects again after a growing pause (2, 4, 8, 16, 30 s) and says why and when.
 */
class Live(private val net: Net, private val scope: CoroutineScope) {
  val state = MutableStateFlow(LiveState())

  private val rate = Rate(windowMs = 5_000)
  private val recentGaps = UsualGap(window = 10)
  private val baseline = Baseline()
  private val echo = StreamEcho()
  private var pings: Job? = null
  private var pingId = 0
  private var socket: WebSocket? = null
  private var generation = 0
  private var symbols: List<String> = emptyList()
  private var openPair: String? = null
  private val books = HashMap<String, BookKeeper>()
  private var reconnectJob: Job? = null
  private var lastGap = 0L

  fun start(symbols: List<String>) {
    this.symbols = symbols
    connect()
  }

  /** The pair screen opened (or closed: null): the book and trades of that pair only. */
  fun watch(symbol: String?) {
    val old = openPair
    openPair = symbol
    val ws = socket ?: return
    if (state.value.status != LiveStatus.LIVE) return
    if (old != null && old != symbol) {
      for (channel in listOf("book", "trade")) ws.send(Kraken.subscribe(channel, listOf(old)).replace("\"subscribe\"", "\"unsubscribe\""))
    }
    if (symbol != null && old != symbol) subscribeDetail(ws, symbol)
  }

  fun reconnectNow() {
    reconnectJob?.cancel()
    socket?.cancel()
    connect()
  }

  private fun subscribeDetail(ws: WebSocket, symbol: String) {
    ws.send(Kraken.subscribe("book", listOf(symbol), depth = 10))
    ws.send(Kraken.subscribe("trade", listOf(symbol)))
  }

  private fun connect() {
    val mine = ++generation
    state.update { it.copy(status = if (it.attempt == 0) LiveStatus.CONNECTING else LiveStatus.RECONNECTING, nextAt = null) }
    pings?.cancel()
    echo.reset()
    socket = net.client.newWebSocket(
      Request.Builder().url(Kraken.SOCKET).header("User-Agent", "dta-demo-markets").build(),
      object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
          if (mine != generation) return
          net.succeeded()
          webSocket.send(Kraken.subscribe("ticker", symbols))
          openPair?.let { subscribeDetail(webSocket, it) }
          state.update { it.copy(status = LiveStatus.LIVE, closeCode = null, nextAt = null) }
          ping(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
          if (mine != generation) return
          message(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
          webSocket.close(code, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
          if (mine == generation) ended(code, Failure.Kind.DROPPED)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          // A connection that breaks without a close frame is code 1006, the same as a browser says.
          if (mine == generation) ended(1006, Failure.kindOf(t))
        }
      },
    )
  }

  private fun ended(code: Int, kind: Failure.Kind) {
    generation++ // whatever else this connection reports (a close after a failure) is already told
    pings?.cancel()
    val offline = net.failed(kind)
    val attempt = state.value.attempt + 1
    val wait = RetryPolicy.reconnectDelayMs(attempt)
    val at = System.currentTimeMillis() + wait
    state.update {
      it.copy(status = if (offline) LiveStatus.OFFLINE else LiveStatus.RECONNECTING, closeCode = code, attempt = attempt, nextAt = at)
    }
    reconnectJob?.cancel()
    reconnectJob = scope.launch {
      delay(wait)
      connect()
    }
  }

  private fun ping(ws: WebSocket) {
    pings?.cancel()
    pings = scope.launch {
      while (true) {
        val id = ++pingId
        echo.sent(id, System.currentTimeMillis())
        ws.send(Kraken.ping(id))
        delay(PING_MS)
      }
    }
  }

  /** How far behind the exchange the prices on screen are, when the stream runs late; else 0. */
  val behindMs: Long get() = echo.behindMs

  private fun message(text: String) {
    val now = System.currentTimeMillis()
    // Every message counts for the stream's pulse, the exchange's heartbeat (about one a second) included.
    val before = state.value.lastMessageAt
    if (before > 0) {
      lastGap = now - before
      recentGaps.add(lastGap)
      baseline.add(lastGap)
    }
    rate.add(now)
    when (val m = Kraken.parseSocket(text)) {
      is Kraken.Socket.Other -> Unit
      is Kraken.Socket.Pong -> echo.answered(m.id, now)
      is Kraken.Socket.Ticker -> state.update {
        it.copy(ticks = it.ticks + (m.symbol to LiveTick(m.last, m.changePct, m.high, m.low, m.volume, m.vwap, m.bid, m.ask, now)))
      }
      is Kraken.Socket.Book -> {
        val kept = books.getOrPut(m.symbol) { BookKeeper() }
        when (kept.apply(m.snapshot, m.bids, m.asks, m.checksum, now)) {
          BookKeeper.Step.SHOW -> state.update { it.copy(book = it.book + (m.symbol to LiveBook(kept.book.bids(), kept.book.asks(), kept.book.spread(), now))) }
          BookKeeper.Step.RESUBSCRIBE -> {
            Log.i("markets", "order book ${m.symbol} missed updates: asking for a fresh one")
            state.update { it.copy(book = it.book - m.symbol, bookReloaded = it.bookReloaded + (m.symbol to now)) }
            socket?.let { ws ->
              ws.send(Kraken.subscribe("book", listOf(m.symbol), depth = 10).replace("\"subscribe\"", "\"unsubscribe\""))
              ws.send(Kraken.subscribe("book", listOf(m.symbol), depth = 10))
            }
          }
          BookKeeper.Step.IGNORE -> Unit
        }
      }
      is Kraken.Socket.Trades -> state.update {
        it.copy(trades = it.trades + (m.symbol to (m.trades.sortedByDescending { t -> t.timeMs } + it.trades[m.symbol].orEmpty()).take(12)))
      }
    }
    state.update { it.copy(lastMessageAt = now, attempt = 0) }
  }

  /** The stream is much slower than it usually is, or runs late: a delay or a pause (FR-075), not a closed connection. */
  fun delayed(now: Long): Boolean {
    val s = state.value
    if (s.status != LiveStatus.LIVE || s.lastMessageAt == 0L) return false
    return echo.late(now) || Staleness.isDelayed(maxOf(now - s.lastMessageAt, lastGap, 0L), baseline.usualMs, floorMs = 1_500, factor = 4)
  }

  fun line(now: Long): NetLine {
    val s = state.value
    val age = if (s.lastMessageAt == 0L) 0 else maxOf(0L, now - s.lastMessageAt)
    val late = delayed(now)
    val behind = echo.behindMs
    return NetworkLine.socket(rate.perSecond(now), age, if (late && behind == 0L) baseline.usualMs else null, behind)
  }
}

/** The stream's usual gap while it was healthy: the median of the first gaps, nudged by faster ones, never by slower ones. */
class Baseline {
  private companion object {
    const val BURST_MS = 20L
  }

  private val first = ArrayList<Long>()
  var usualMs: Long? = null
    private set

  fun add(gapMs: Long) {
    // Messages that arrive together are one arrival: counted, they would make the usual gap nothing ("usually 0 ms").
    if (gapMs < BURST_MS) return
    val usual = usualMs
    if (usual == null) {
      first += gapMs
      if (first.size >= 20) usualMs = first.sorted()[first.size / 2]
    } else if (gapMs < usual * 3) {
      usualMs = (usual * 0.9 + gapMs * 0.1).toLong()
    }
  }
}
