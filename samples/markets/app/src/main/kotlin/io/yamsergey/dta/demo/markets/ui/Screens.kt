package io.yamsergey.dta.demo.markets.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.yamsergey.dta.demo.markets.core.Failure
import io.yamsergey.dta.demo.markets.core.MarketPair
import io.yamsergey.dta.demo.markets.core.NetLine
import io.yamsergey.dta.demo.markets.core.NetworkLine
import io.yamsergey.dta.demo.markets.core.PriceFormat
import io.yamsergey.dta.demo.markets.core.Range
import io.yamsergey.dta.demo.markets.core.RetryPolicy
import io.yamsergey.dta.demo.markets.core.Staleness
import io.yamsergey.dta.demo.markets.core.Ticker
import io.yamsergey.dta.demo.markets.data.Fetch
import io.yamsergey.dta.demo.markets.data.FetchError
import io.yamsergey.dta.demo.markets.data.LiveStatus
import io.yamsergey.dta.demo.markets.data.MarketsModel
import java.util.TimeZone

private enum class Tab(val label: String, val glyph: String) { MARKETS("Markets", "◫"), WATCHLIST("Watchlist", "☆"), SETTINGS("Settings", "⚙") }

/** The price shown for a pair, where it came from and how old it is. */
private data class Quote(val last: Double, val changePct: Double, val at: Long)

private fun offsetAt(t: Long) = TimeZone.getDefault().getOffset(t).toLong()
private fun clock(t: Long) = Staleness.asOf(t, offsetAt(t)).removePrefix("as of ").take(5)

@Composable
fun MarketsRoot(model: MarketsModel) {
  var tab by rememberSaveable { mutableStateOf(Tab.MARKETS) }
  val open by model.openPair.collectAsState()
  val now by rememberNow()
  val live by model.live.state.collectAsState()
  val hit by model.alertHit.collectAsState()
  val offline = now.let { model.net.offline || live.status == LiveStatus.OFFLINE }
  val p = pal
  BackHandler(enabled = open != null) { model.open(null) }

  Column(Modifier.fillMaxSize().background(p.bg).statusBarsPadding()) {
    if (offline) {
      val last = maxOf(live.lastMessageAt, model.tickers.state.value.dataAt)
      Row(Modifier.fillMaxWidth().background(Color(0xFF3A2F12)).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("⦸ You're offline" + (if (last > 0) " · prices from ${clock(last)}" else "") + " · retrying", color = Color(0xFFF0C060), fontSize = 13.sp)
      }
    }
    hit?.let { h ->
      Banner("🔔 ${h.symbol} reached ${PriceFormat.price(h.level)} (now ${PriceFormat.price(h.price)})", NetLine.Tone.WARN, "Dismiss") { model.alertHit.value = null }
    }
    Box(Modifier.weight(1f)) {
      val symbol = open
      if (symbol != null) PairScreen(model, symbol, now, offline) else when (tab) {
        Tab.MARKETS -> MarketsScreen(model, now, offline, watchOnly = false)
        Tab.WATCHLIST -> WatchlistScreen(model, now, offline)
        Tab.SETTINGS -> SettingsScreen(model)
      }
    }
    if (open == null) {
      NavigationBar(containerColor = p.bg) {
        Tab.entries.forEach { t ->
          NavigationBarItem(
            selected = tab == t, onClick = { tab = t },
            icon = { Text(t.glyph, fontSize = 18.sp) }, label = { Text(t.label, fontSize = 12.sp) },
            colors = NavigationBarItemDefaults.colors(indicatorColor = p.card2, selectedTextColor = p.txt, unselectedTextColor = p.mut, selectedIconColor = p.txt, unselectedIconColor = p.mut),
          )
        }
      }
    }
  }
}

// ---- helpers shared by screens -------------------------------------------------------------------------------------

private fun quotes(model: MarketsModel, pairs: List<MarketPair>?, rest: Map<String, Ticker>?, restAt: Long, live: io.yamsergey.dta.demo.markets.data.LiveState): Map<String, Quote> {
  val out = HashMap<String, Quote>()
  pairs?.forEach { pair ->
    val t = rest?.get(pair.key)
    if (t != null) out[pair.symbol] = Quote(t.last, t.changePct, restAt)
  }
  live.ticks.forEach { (symbol, t) -> out[symbol] = Quote(t.last, t.changePct, t.at) }
  return out
}

@Composable
private fun LiveStatusPill(model: MarketsModel, now: Long, offline: Boolean) {
  val live by model.live.state.collectAsState()
  when {
    offline -> LivePill("Offline", on = false)
    live.status == LiveStatus.LIVE && model.live.delayed(now) -> Pill("Live · delayed", NetLine.Tone.WARN, dot = true)
    live.status == LiveStatus.LIVE -> LivePill("Live", on = true)
    live.status == LiveStatus.CONNECTING -> LivePill("Connecting…", on = false)
    else -> LivePill("Reconnecting…", on = false)
  }
}

@Composable
private fun ReconnectBanner(model: MarketsModel, now: Long) {
  val live by model.live.state.collectAsState()
  if (live.status != LiveStatus.RECONNECTING || live.attempt == 0) return
  val next = live.nextAt?.let { RetryPolicy.countdown(it - now) }
  val why = live.closeCode?.let { "the connection closed ($it)" } ?: "the connection dropped"
  Banner("⟳ Live prices stopped: $why. Attempt ${live.attempt}" + (next?.let { " · next in $it" } ?: ""), NetLine.Tone.WARN, "Reconnect now") { model.live.reconnectNow() }
}

/** The error of a call as a card: what happened, the request, and the way out. */
@Composable
private fun FetchErrorCard(fetch: Fetch<*>, now: Long, what: String?, liveStillUpdates: Boolean, onTryAgain: () -> Unit, timeoutMs: Long, said: String? = null) {
  val e: FetchError = fetch.error ?: return
  val since = if (fetch.dataAt > 0) clock(fetch.dataAt) else null
  val retryAt = fetch.retryAt
  if (retryAt != null) {
    ErrorCard("⏳", Failure.title(Failure.Kind.HTTP, 429, timeoutMs), said ?: Failure.retryDetail(RetryPolicy.countdown(retryAt - now), what, since), e.requestLine) {
      SmallButton("Try now", onClick = onTryAgain)
    }
    return
  }
  val icon = when (e.kind) { Failure.Kind.HTTP -> "⚠"; Failure.Kind.TIMEOUT -> "⌛"; Failure.Kind.DROPPED -> "⛓"; Failure.Kind.UNREACHABLE -> "⦸" }
  val title = e.exchange ?: Failure.title(e.kind, e.status, e.timeoutMs)
  val detail = said ?: Failure.detail(e.kind, e.status, what, if (what != null) since else null, liveStillUpdates)
  ErrorCard(icon, title, detail, e.requestLine) { SmallButton("Try again", primary = true, onClick = onTryAgain) }
}

@Composable
private fun PriceRow(pair: MarketPair, quote: Quote?, spark: List<Double>?, now: Long, stale: Boolean, showAge: Boolean, behind: Long = 0, onClick: () -> Unit) {
  val p = pal
  var flash by remember { mutableStateOf(false) }
  LaunchedEffect(quote?.last) { if (quote != null) { flash = true; kotlinx.coroutines.delay(450); flash = false } }
  val up = (quote?.changePct ?: 0.0) >= 0
  Row(
    Modifier.fillMaxWidth().alpha(if (stale) 0.55f else 1f).background(if (flash) p.up.copy(alpha = .08f) else Color.Transparent).clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    CoinBadge(pair.base)
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(pair.base, color = p.txt, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        if (showAge && quote != null) Text(Staleness.ageText(now - quote.at + behind), color = p.warn, fontSize = 11.sp, modifier = Modifier.padding(start = 6.dp))
      }
      Text(if (stale && quote != null) Staleness.asOf(quote.at, offsetAt(quote.at)) else pair.symbol, color = p.mut, fontSize = 12.5.sp)
    }
    if (!stale && spark != null) Spark(spark, if (up) p.up else p.dn)
    Column(horizontalAlignment = Alignment.End, modifier = Modifier.width(100.dp)) {
      Text(quote?.let { PriceFormat.price(it.last) } ?: "…", color = p.txt, fontSize = 15.sp, fontWeight = FontWeight.Medium)
      if (quote != null) Badge(quote.changePct)
    }
  }
}

@Composable
private fun Badge(pct: Double) {
  val p = pal
  val c = if (pct >= 0) p.up else p.dn
  Text(PriceFormat.pct(pct), color = c, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 2.dp).clip(RoundedCornerShape(7.dp)).background(c.copy(alpha = .14f)).padding(horizontal = 7.dp, vertical = 1.dp))
}

@Composable
private fun Title(text: String, right: @Composable () -> Unit = {}) {
  Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(text, color = pal.txt, fontSize = 28.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
    right()
  }
}

// ---- Markets --------------------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MarketsScreen(model: MarketsModel, now: Long, offline: Boolean, watchOnly: Boolean) {
  val p = pal
  val pairsF by model.pairs.state.collectAsState()
  val tickersF by model.tickers.state.collectAsState()
  val live by model.live.state.collectAsState()
  val sparks by model.sparks.collectAsState()
  val watchlist by model.prefs.watchlist.collectAsState()
  val showNet by model.prefs.showNetwork.collectAsState()
  val timeout by model.prefs.timeoutMs.collectAsState()
  val dismissed by model.prefs.firstRunCardDismissed.collectAsState()
  var query by rememberSaveable { mutableStateOf("") }
  var filter by rememberSaveable { mutableStateOf("Watchlist") }

  val pairs = (pairsF.data ?: emptyList()).sortedBy { MarketsModel.DEFAULT_SYMBOLS.indexOf(it.symbol).let { i -> if (i < 0) 99 else i } }
  val q = quotes(model, pairs, tickersF.data, tickersF.dataAt, live)
  val stale = offline || live.status == LiveStatus.RECONNECTING || live.status == LiveStatus.OFFLINE
  val delayed = model.live.delayed(now)
  val shown = pairs.filter { pair ->
    (query.isBlank() || pair.symbol.contains(query.trim(), ignoreCase = true)) && when (filter) {
      "Watchlist" -> pair.symbol in watchlist
      "Gainers" -> (q[pair.symbol]?.changePct ?: 0.0) > 0
      "Losers" -> (q[pair.symbol]?.changePct ?: 0.0) < 0
      else -> true
    }
  }.let { list -> if (filter == "Gainers") list.sortedByDescending { q[it.symbol]?.changePct } else if (filter == "Losers") list.sortedBy { q[it.symbol]?.changePct } else list }

  Column(Modifier.fillMaxSize()) {
    TopBar(visible = tickersF.running && now - tickersF.startedAt > Fetch.SLOW_AFTER_MS, fraction = tickersF.line(now)?.progress)
    LazyColumn(Modifier.weight(1f)) {
      item { Title("Markets") { LiveStatusPill(model, now, offline) } }
      item { ReconnectBanner(model, now) }
      item {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().height(46.dp).clip(RoundedCornerShape(23.dp)).background(p.card2).padding(horizontal = 18.dp), contentAlignment = Alignment.CenterStart) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text("⌕", color = p.mut, fontSize = 18.sp)
            Spacer(Modifier.width(10.dp))
            Box(Modifier.weight(1f)) {
              if (query.isEmpty()) Text("Search pairs", color = p.mut)
              BasicTextField(query, { query = it }, singleLine = true, textStyle = TextStyle(color = p.txt, fontSize = 16.sp), cursorBrush = androidx.compose.ui.graphics.SolidColor(p.acc), modifier = Modifier.fillMaxWidth())
            }
          }
        }
      }
      item {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          listOf("Watchlist", "All", "Gainers", "Losers").forEach { c ->
            val on = filter == c
            Text(c, color = if (on) p.bg else p.mut, fontSize = 13.sp, fontWeight = if (on) FontWeight.Medium else FontWeight.Normal, maxLines = 1,
              modifier = Modifier.height(32.dp).clip(RoundedCornerShape(16.dp)).background(if (on) p.txt else p.card2).clickable { filter = c }.padding(horizontal = 14.dp, vertical = 6.dp))
          }
        }
      }
      if (!dismissed) item {
        val state = rememberSwipeToDismissBoxState()
        LaunchedEffect(state.currentValue) { if (state.currentValue != SwipeToDismissBoxValue.Settled) model.prefs.dismissFirstRunCard() }
        SwipeToDismissBox(state, backgroundContent = {}) {
          Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color(0xFF3DDC84).copy(alpha = .10f)).padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(30.dp).clip(CircleShape).background(Color(0xFF3DDC84)), contentAlignment = Alignment.Center) { Text("DTA", color = Color(0xFF0B0E13), fontSize = 10.sp, fontWeight = FontWeight.Bold) }
            Column(Modifier.padding(start = 12.dp).weight(1f)) {
              Text("See this app's traffic", color = p.txt, fontWeight = FontWeight.Medium)
              Text("Open “Markets · DTA” or pull down the notification", color = p.mut, fontSize = 13.sp)
            }
            Text("✕", color = p.mut, modifier = Modifier.clickable { model.prefs.dismissFirstRunCard() }.padding(8.dp))
          }
        }
      }
      item {
        val watched = pairs.filter { it.symbol in watchlist }.mapNotNull { q[it.symbol]?.changePct }
        if (watched.isNotEmpty()) Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF1F3B73), Color(0xFF0F1A33)))).padding(14.dp)) {
          Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f)) {
              Text("Watchlist today", color = Color.White.copy(alpha = .75f), fontSize = 12.sp)
              val avg = watched.average()
              Text(PriceFormat.pct(avg) + (if (avg >= 0) " ▲" else " ▼"), color = if (avg >= 0) Color(0xFF7EF0B7) else Color(0xFFFF9AA4), fontSize = 20.sp)
            }
            Column(Modifier.weight(1f)) {
              Text("Updates", color = Color.White.copy(alpha = .75f), fontSize = 12.sp)
              Text(model.live.line(now).text.substringAfter("· ").substringBefore(" msg/s").let { "$it/s" }, color = Color.White, fontSize = 20.sp)
            }
          }
          // The live stream's line, under the card it feeds.
          if (showNet) {
            val ws = model.live.line(now)
            Text(ws.text, color = if (ws.tone == NetLine.Tone.WARN) Color(0xFFF0C060) else Color.White.copy(alpha = .65f), fontFamily = Mono, fontSize = 11.5.sp, modifier = Modifier.padding(top = 10.dp))
          }
        }
      }
      item {
        if (pairsF.error != null && pairsF.data == null) FetchErrorCard(pairsF, now, null, false, { model.refresh() }, timeout)
        else if (tickersF.error != null) FetchErrorCard(tickersF, now, "prices", true, { model.refresh() }, timeout)
      }
      if (pairsF.data == null && pairsF.error == null) items(5) { Box(Modifier.padding(horizontal = 18.dp, vertical = 14.dp).fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp)).background(p.card2)) }
      if (pairsF.data != null && shown.isEmpty()) item { Text(if (filter == "Watchlist") "Nothing watched yet. Open a pair and tap ☆." else "No pairs match.", color = p.mut, modifier = Modifier.padding(24.dp)) }
      items(shown, key = { it.symbol }) { pair ->
        val quote = q[pair.symbol]
        PriceRow(pair, quote, sparks[pair.symbol], now, stale, showAge = delayed && !stale, behind = model.live.behindMs) { model.open(pair.symbol) }
      }
      item { NetFoot(tickersF.line(now) ?: pairsF.line(now), showNet, Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) }
      item { Attribution() }
    }
  }
}

@Composable
private fun Attribution() {
  Text("Market data: Kraken public API (REST and WebSocket) · no account, no key · no trading in this app", color = pal.mut, fontSize = 11.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp))
}

// ---- Watchlist ------------------------------------------------------------------------------------------------------

@Composable
private fun WatchlistScreen(model: MarketsModel, now: Long, offline: Boolean) {
  val pairsF by model.pairs.state.collectAsState()
  val tickersF by model.tickers.state.collectAsState()
  val live by model.live.state.collectAsState()
  val watchlist by model.prefs.watchlist.collectAsState()
  val alerts by model.prefs.alerts.collectAsState()
  val sparks by model.sparks.collectAsState()
  val pairs = (pairsF.data ?: emptyList()).filter { it.symbol in watchlist }.sortedBy { MarketsModel.DEFAULT_SYMBOLS.indexOf(it.symbol).let { i -> if (i < 0) 99 else i } }
  val q = quotes(model, pairsF.data, tickersF.data, tickersF.dataAt, live)
  val stale = offline || live.status == LiveStatus.RECONNECTING || live.status == LiveStatus.OFFLINE
  LazyColumn(Modifier.fillMaxSize()) {
    item { Title("Watchlist") { LiveStatusPill(model, now, offline) } }
    item { ReconnectBanner(model, now) }
    if (pairs.isEmpty()) item { Text("Nothing watched yet. Open a pair in Markets and tap ☆.", color = pal.mut, modifier = Modifier.padding(24.dp)) }
    items(pairs, key = { it.symbol }) { pair ->
      PriceRow(pair, q[pair.symbol], sparks[pair.symbol], now, stale, showAge = false) { model.open(pair.symbol) }
    }
    if (alerts.isNotEmpty()) item {
      Card(Modifier.padding(top = 10.dp)) {
        CardTitle("Price alerts")
        alerts.forEach { (symbol, level) ->
          Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column {
              Text("$symbol above ${PriceFormat.price(level)}", color = pal.txt, fontWeight = FontWeight.Medium)
              Text("checked on the live price, on this phone", color = pal.mut, fontSize = 12.sp)
            }
            Text("Remove", color = pal.acc, modifier = Modifier.clickable { model.prefs.setAlert(symbol, null) }.padding(8.dp))
          }
        }
      }
    }
    item { Attribution() }
  }
}

// ---- Pair -----------------------------------------------------------------------------------------------------------

@Composable
private fun PairScreen(model: MarketsModel, symbol: String, now: Long, offline: Boolean) {
  val p = pal
  val pairsF by model.pairs.state.collectAsState()
  val tickersF by model.tickers.state.collectAsState()
  val chartF by model.chart.state.collectAsState()
  val live by model.live.state.collectAsState()
  val watchlist by model.prefs.watchlist.collectAsState()
  val alerts by model.prefs.alerts.collectAsState()
  val showNet by model.prefs.showNetwork.collectAsState()
  val timeout by model.prefs.timeoutMs.collectAsState()
  val range = model.chartFor.collectAsState().value?.second ?: Range.D1
  val pair = pairsF.data?.firstOrNull { it.symbol == symbol }
  val base = symbol.substringBefore('/')
  val rest = pair?.let { tickersF.data?.get(it.key) }
  val tick = live.ticks[symbol]
  val last = tick?.last ?: rest?.last
  val changePct = tick?.changePct ?: rest?.changePct ?: 0.0
  val change = if (last != null) PriceFormat.changeAmount(last, changePct) else null
  val stale = offline || live.status == LiveStatus.RECONNECTING || live.status == LiveStatus.OFFLINE
  val up = changePct >= 0
  var alertDialog by remember { mutableStateOf(false) }
  val chartLine = chartF.line(now)
  val waiting = chartF.running && now - chartF.startedAt > Fetch.SLOW_AFTER_MS

  Column(Modifier.fillMaxSize()) {
    TopBar(visible = waiting, fraction = chartLine?.progress)
    LazyColumn(Modifier.weight(1f)) {
      item {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          Text("←", color = p.txt, fontSize = 18.sp, modifier = Modifier.size(36.dp).clip(CircleShape).background(p.card2).clickable { model.open(null) }.padding(top = 5.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
          Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) { CoinBadge(base, 30.dp); Text(symbol, color = p.txt, fontSize = 17.sp, fontWeight = FontWeight.Medium) }
          LiveStatusPill(model, now, offline)
          Text(if (symbol in watchlist) "★" else "☆", color = if (symbol in watchlist) p.warn else p.txt, fontSize = 18.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.size(36.dp).clip(CircleShape).background(p.card2).clickable { model.prefs.toggleWatch(symbol) }.padding(top = 5.dp))
        }
      }
      item { ReconnectBanner(model, now) }
      item {
        Column(Modifier.padding(horizontal = 20.dp).alpha(if (stale) 0.55f else 1f)) {
          Text(last?.let { PriceFormat.price(it) } ?: "…", color = p.txt, fontSize = 40.sp, fontWeight = FontWeight.SemiBold)
          if (last != null) Text((if (up) "▲ " else "▼ ") + (change?.let { PriceFormat.signed(it) + " (" } ?: "(") + PriceFormat.pct(changePct) + ") today", color = if (up) p.up else p.dn, fontSize = 14.sp, fontWeight = FontWeight.Medium)
          val at = tick?.at ?: tickersF.dataAt
          if (stale && at > 0) Text(Staleness.asOf(at, offsetAt(at)), color = p.mut, fontSize = 12.sp)
          else if (model.live.delayed(now) && tick != null) Text(Staleness.ageText(now - tick.at + model.live.behindMs), color = p.warn, fontSize = 12.sp)
        }
      }
      // The chart on screen may be an earlier range's: it keeps its own name while another loads or after one failed.
      val kept = if (chartF.data != null) Range.ofPath(chartF.dataPath) else null
      item { if (chartF.error != null) FetchErrorCard(chartF, now, null, true, { if (chartF.retryAt != null) model.loadChart(symbol, range) else model.chart.retry() }, timeout,
        chartF.dataAt.takeIf { it > 0 }?.let(::clock).let { since ->
          val retryAt = chartF.retryAt
          if (retryAt != null) Failure.chartRetry(RetryPolicy.countdown(retryAt - now), since, range, kept) else Failure.chartDetail(chartF.error!!.kind, chartF.error!!.status, since, range, kept)
        }) }
      item {
        Card(Modifier.padding(top = 6.dp)) {
          val drawsPartial = chartF.running && (chartF.partial?.size ?: 0) >= 2
          CardTitle("Chart · ${(if (drawsPartial) range else kept ?: range).label}") { if (waiting) Pill("⏱ ${NetworkLine.duration(now - chartF.startedAt)}", NetLine.Tone.WARN) }
          Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Range.entries.forEach { r ->
              val on = r == range
              Text(r.label, color = if (on) p.txt else p.mut, fontSize = 13.sp, fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(if (on) p.card2 else Color.Transparent).clickable { model.loadChart(symbol, r) }.padding(horizontal = 12.dp, vertical = 5.dp))
            }
          }
          val closes = (chartF.partial?.takeIf { chartF.running && it.size >= 2 } ?: chartF.data)?.map { it.close }
          if (closes != null && closes.size >= 2) LineChart(closes, if (closes.last() >= closes.first()) p.up else p.dn, Modifier.fillMaxWidth().height(150.dp).alpha(if (chartF.running || chartF.error != null) 0.45f else 1f))
          else Box(Modifier.fillMaxWidth().height(150.dp).padding(vertical = 12.dp).clip(RoundedCornerShape(14.dp)).background(p.card2.copy(alpha = if (chartF.error == null) 1f else .4f)))
          NetFoot(chartLine, showNet, action = if (chartF.running) ({ Text("Cancel", color = p.acc, fontFamily = Mono, fontSize = 11.5.sp, modifier = Modifier.clickable { model.chart.cancel() }) }) else null)
        }
      }
      item {
        val book = live.book[symbol]
        Card {
          CardTitle("Order book") { Text(book?.spread?.let { "spread ${PriceFormat.compact(it)}" } ?: "", color = p.mut, fontSize = 12.sp) }
          Row(Modifier.alpha(if (stale) 0.55f else 1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val bids = book?.bids.orEmpty().take(5); val asks = book?.asks.orEmpty().take(5)
            val maxQty = (bids + asks).maxOfOrNull { it.qty } ?: 1.0
            Column(Modifier.weight(1f)) { bids.forEach { BookRow(PriceFormat.qty(it.qty), PriceFormat.price(it.price), (it.qty / maxQty).toFloat(), p.up, bid = true) } }
            Column(Modifier.weight(1f)) { asks.forEach { BookRow(PriceFormat.qty(it.qty), PriceFormat.price(it.price), (it.qty / maxQty).toFloat(), p.dn, bid = false) } }
          }
          if (live.bookReloaded[symbol]?.let { now - it < 6_000 } == true) Text("The book missed updates: reloaded", color = p.warn, fontSize = 13.sp)
          if (book == null) Text("Waiting for the book…", color = p.mut, fontSize = 13.sp)
          NetFoot(model.live.line(now), showNet)
        }
      }
      item {
        Card {
          CardTitle("Last 24 hours")
          Row(Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) { Stat("High", (tick?.high ?: rest?.high24h)?.let(PriceFormat::price)); Spacer(Modifier.height(8.dp)); Stat("Volume", (tick?.volume ?: rest?.volume24h)?.let { PriceFormat.qty(it) + " $base" }) }
            Column(Modifier.weight(1f)) { Stat("Low", (tick?.low ?: rest?.low24h)?.let(PriceFormat::price)); Spacer(Modifier.height(8.dp)); Stat("VWAP", (tick?.vwap ?: rest?.vwap24h)?.let(PriceFormat::price)) }
          }
          NetFoot(tickersF.line(now), showNet)
        }
      }
      item {
        Card {
          CardTitle("Recent trades") { Text("live", color = p.mut, fontSize = 12.sp) }
          val trades = live.trades[symbol].orEmpty().take(6)
          if (trades.isEmpty()) Text("Waiting for trades…", color = p.mut, fontSize = 13.sp)
          trades.forEach { t ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
              Text(Staleness.asOf(t.timeMs, offsetAt(t.timeMs)).removePrefix("as of "), color = p.mut, fontFamily = Mono, fontSize = 12.5.sp)
              Text(PriceFormat.price(t.price), color = if (t.buy) p.up else p.dn, fontFamily = Mono, fontSize = 12.5.sp)
              Text(PriceFormat.qty(t.qty), color = p.txt, fontFamily = Mono, fontSize = 12.5.sp)
            }
          }
          NetFoot(model.live.line(now), showNet)
        }
      }
      item {
        Card {
          CardTitle("Alert")
          val level = alerts[symbol]
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
              Text(if (level != null) "Above ${PriceFormat.price(level)}" else "No alert", color = p.txt, fontWeight = FontWeight.Medium)
              Text("checked on the live price, on this phone", color = p.mut, fontSize = 12.sp)
            }
            Text(if (level != null) "On" else "Set", color = if (level != null) p.bg else p.txt, fontSize = 13.sp, modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(if (level != null) p.txt else p.card2).clickable { alertDialog = true }.padding(horizontal = 14.dp, vertical = 5.dp))
          }
        }
      }
      item { Attribution() }
    }
    Row(Modifier.fillMaxWidth().background(p.bg).padding(horizontal = 14.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      val watching = symbol in watchlist
      Box(Modifier.weight(1f).height(46.dp).clip(RoundedCornerShape(23.dp)).background(p.card2).clickable { model.prefs.toggleWatch(symbol) }, contentAlignment = Alignment.Center) { Text(if (watching) "★ Watching" else "☆ Watch", color = p.txt, fontWeight = FontWeight.SemiBold) }
      Box(Modifier.weight(1f).height(46.dp).clip(RoundedCornerShape(23.dp)).background(p.up).clickable { alertDialog = true }, contentAlignment = Alignment.Center) { Text("🔔 Price alert", color = Color(0xFF04140C), fontWeight = FontWeight.SemiBold) }
    }
  }
  if (alertDialog) AlertDialogFor(model, symbol, last, alerts[symbol]) { alertDialog = false }
}

@Composable
private fun Stat(label: String, value: String?) {
  Column { Text(label, color = pal.mut, fontSize = 11.5.sp); Text(value ?: "…", color = pal.txt, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
}

@Composable
private fun BookRow(qty: String, price: String, depth: Float, color: Color, bid: Boolean) {
  Box(Modifier.fillMaxWidth().height(20.dp)) {
    Box(Modifier.align(if (bid) Alignment.CenterEnd else Alignment.CenterStart).fillMaxWidth(depth.coerceIn(0.05f, 1f)).height(16.dp).clip(RoundedCornerShape(4.dp)).background(color.copy(alpha = .18f)))
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
      if (bid) { Text(qty, color = pal.txt, fontFamily = Mono, fontSize = 12.5.sp); Text(price, color = color, fontFamily = Mono, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Clip) }
      else { Text(price, color = color, fontFamily = Mono, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Clip); Text(qty, color = pal.txt, fontFamily = Mono, fontSize = 12.5.sp) }
    }
  }
}

@Composable
private fun AlertDialogFor(model: MarketsModel, symbol: String, last: Double?, current: Double?, onClose: () -> Unit) {
  var text by remember { mutableStateOf((current ?: last?.let { it * 1.02 })?.let { String.format(java.util.Locale.ROOT, "%.2f", it) } ?: "") }
  AlertDialog(
    onDismissRequest = onClose,
    title = { Text("Price alert · $symbol") },
    text = {
      Column {
        Text("Tell me when the live price is at or above", color = pal.mut, fontSize = 13.sp)
        BasicTextField(text, { text = it }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), textStyle = TextStyle(color = pal.txt, fontSize = 20.sp),
          cursorBrush = androidx.compose.ui.graphics.SolidColor(pal.acc), modifier = Modifier.fillMaxWidth().padding(top = 12.dp).clip(RoundedCornerShape(12.dp)).background(pal.card2).padding(12.dp))
      }
    },
    confirmButton = { TextButton(onClick = { text.toDoubleOrNull()?.let { model.prefs.setAlert(symbol, it) }; onClose() }) { Text("Save") } },
    dismissButton = { TextButton(onClick = { if (current != null) model.prefs.setAlert(symbol, null); onClose() }) { Text(if (current != null) "Remove" else "Cancel") } },
  )
}

// ---- Settings -------------------------------------------------------------------------------------------------------

@Composable
private fun SettingsScreen(model: MarketsModel) {
  val p = pal
  val show by model.prefs.showNetwork.collectAsState()
  val timeout by model.prefs.timeoutMs.collectAsState()
  LazyColumn(Modifier.fillMaxSize()) {
    item { Title("Settings") }
    item {
      Card {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Column(Modifier.weight(1f)) { Text("Show network details", color = p.txt, fontWeight = FontWeight.Medium); Text("Status, time and size under every card", color = p.mut, fontSize = 13.sp) }
          Switch(show, { model.prefs.setShowNetwork(it) })
        }
      }
    }
    item {
      Card {
        Text("Request timeout", color = p.txt, fontWeight = FontWeight.Medium)
        Text("How long to wait for an answer", color = p.mut, fontSize = 13.sp)
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          listOf(5_000L, 10_000L, 20_000L).forEach { ms ->
            val on = ms == timeout
            Text("${ms / 1000} s", color = if (on) p.bg else p.mut, fontSize = 13.sp, modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(if (on) p.txt else p.card2).clickable { model.prefs.setTimeout(ms) }.padding(horizontal = 14.dp, vertical = 5.dp))
          }
        }
      }
    }
    item {
      Card {
        Text("Try it with DTA", color = p.txt, fontWeight = FontWeight.Medium)
        Text("Open “Markets · DTA” → a request → Add rule: Delay, Slow network, Error, Fail, Offline; for the live connection: Delay messages, Pause stream, Drop connection. This app shows what each one does.", color = p.mut, fontSize = 13.sp)
      }
    }
    item {
      Card {
        Text("Data", color = p.txt, fontWeight = FontWeight.Medium)
        Text("Market data comes from Kraken's public API: pairs, prices and price history over HTTP, live prices, order book and trades over one WebSocket. No account, no key. Markets only shows data: no buying or selling.", color = p.mut, fontSize = 13.sp)
      }
    }
  }
}
