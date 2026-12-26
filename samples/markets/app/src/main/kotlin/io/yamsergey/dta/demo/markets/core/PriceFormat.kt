package io.yamsergey.dta.demo.markets.core

import java.util.Locale
import kotlin.math.abs

/** Numbers as the screens show them: grouped thousands, decimals by size, a real minus sign. */
object PriceFormat {
  private fun grouped(v: Double, decimals: Int): String {
    val s = String.format(Locale.ROOT, "%.${decimals}f", abs(v))
    val whole = s.substringBefore('.')
    val frac = if ('.' in s) "." + s.substringAfter('.') else ""
    val withSpaces = whole.reversed().chunked(3).joinToString(" ").reversed()
    return (if (v < 0) "−" else "") + withSpaces + frac
  }

  fun price(v: Double): String = grouped(v, if (abs(v) >= 100) 2 else if (abs(v) >= 0.1) 4 else 6)

  fun qty(v: Double): String = grouped(v, if (abs(v) >= 1000) 1 else if (abs(v) >= 0.01) 3 else 4)

  fun pct(v: Double): String = (if (v < 0) "−" else "+") + String.format(Locale.ROOT, "%.2f", abs(v)) + "%"

  fun signed(v: Double): String = (if (v < 0) "−" else "+") + grouped(abs(v), if (abs(v) >= 100) 2 else 4)

  /** How much the price moved for it to be [changePct] percent from where it started: one basis for amount, percent and arrow. */
  fun changeAmount(last: Double, changePct: Double): Double = if (last == 0.0) 0.0 else last - last / (1 + changePct / 100)

  /** A small number as short as it can be: the spread of a book. */
  fun compact(v: Double): String = String.format(Locale.ROOT, "%.6f", v).trimEnd('0').trimEnd('.')
}
