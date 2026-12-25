package io.yamsergey.dta.demo.markets.core

import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.max

/** How old a price is and when a stream counts as delayed. */
object Staleness {
  const val DELAYED_FLOOR_MS = 3_000L
  const val DELAYED_FACTOR = 8

  fun ageText(ageMs: Long): String = when {
    ageMs < 1_000 -> "now"
    ageMs < 60_000 -> "${ageMs / 1000} s ago"
    ageMs < 3_600_000 -> "${ageMs / 60_000} min ago"
    else -> "${ageMs / 3_600_000} h ago"
  }

  /** "as of 14:04:51" in the zone given as its offset from UTC. */
  fun asOf(epochMs: Long, utcOffsetMs: Long): String {
    val day = ((epochMs + utcOffsetMs) % 86_400_000L + 86_400_000L) % 86_400_000L
    val s = day / 1000
    return String.format(Locale.ROOT, "as of %02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
  }

  /** Silent for more than eight usual gaps, and never before the floor (3 s unless the caller knows better). */
  fun isDelayed(ageMs: Long, usualGapMs: Long?, floorMs: Long = DELAYED_FLOOR_MS, factor: Int = DELAYED_FACTOR): Boolean =
    ageMs > max(floorMs, (usualGapMs ?: 0) * factor)
}

/** The usual gap between messages: the median of the last few. */
class UsualGap(private val window: Int = 30) {
  private val gaps = ArrayDeque<Long>()

  @Synchronized fun add(gapMs: Long) {
    gaps.addLast(gapMs)
    while (gaps.size > window) gaps.removeFirst()
  }

  val usualMs: Long?
    @Synchronized get() = if (gaps.isEmpty()) null else gaps.sorted()[gaps.size / 2]
}

/** Messages per second over the last few seconds. */
class Rate(private val windowMs: Long = 5_000) {
  private val times = ArrayDeque<Long>()

  @Synchronized fun add(nowMs: Long) {
    times.addLast(nowMs)
  }

  @Synchronized fun perSecond(now: Long): Double {
    while (times.isNotEmpty() && times.first() <= now - windowMs) times.removeFirst()
    return times.size * 1000.0 / windowMs
  }
}
