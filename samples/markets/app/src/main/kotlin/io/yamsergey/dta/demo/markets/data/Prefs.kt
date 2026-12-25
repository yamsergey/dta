package io.yamsergey.dta.demo.markets.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow

/** The app's own settings, watchlist and price alerts: this phone only, no account. */
class Prefs(context: Context) {
  private val sp = context.getSharedPreferences("markets", Context.MODE_PRIVATE).also { p ->
    // Write the defaults once so the settings file exists from the first launch.
    if (!p.contains("timeoutMs")) p.edit().putBoolean("showNetwork", true).putLong("timeoutMs", 10_000L).putStringSet("watchlist", DEFAULT_WATCHLIST).apply()
  }

  val showNetwork = MutableStateFlow(sp.getBoolean("showNetwork", true))
  val timeoutMs = MutableStateFlow(sp.getLong("timeoutMs", 10_000L))
  val watchlist = MutableStateFlow(sp.getStringSet("watchlist", DEFAULT_WATCHLIST)!!.toSet())
  /** Symbol to the price it should cross (above). */
  val alerts = MutableStateFlow(sp.getStringSet("alerts", emptySet())!!.mapNotNull { e -> e.split('=').takeIf { it.size == 2 }?.let { it[0] to (it[1].toDoubleOrNull() ?: return@let null) } }.toMap())
  val firstRunCardDismissed = MutableStateFlow(sp.getBoolean("firstRunCardDismissed", false))

  fun setShowNetwork(on: Boolean) { showNetwork.value = on; sp.edit().putBoolean("showNetwork", on).apply() }
  fun setTimeout(ms: Long) { timeoutMs.value = ms; sp.edit().putLong("timeoutMs", ms).apply() }
  fun dismissFirstRunCard() { firstRunCardDismissed.value = true; sp.edit().putBoolean("firstRunCardDismissed", true).apply() }

  fun toggleWatch(symbol: String) {
    val next = if (symbol in watchlist.value) watchlist.value - symbol else watchlist.value + symbol
    watchlist.value = next
    sp.edit().putStringSet("watchlist", next).apply()
  }

  fun setAlert(symbol: String, above: Double?) {
    val next = if (above == null) alerts.value - symbol else alerts.value + (symbol to above)
    alerts.value = next
    sp.edit().putStringSet("alerts", next.map { "${it.key}=${it.value}" }.toSet()).apply()
  }

  companion object {
    val DEFAULT_WATCHLIST = setOf("BTC/USD", "ETH/USD", "SOL/USD", "XRP/USD", "DOGE/USD")
  }
}
