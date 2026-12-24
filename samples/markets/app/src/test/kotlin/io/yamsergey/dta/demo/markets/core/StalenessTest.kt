package io.yamsergey.dta.demo.markets.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StalenessTest {
  @Test fun `age of a price`() {
    assertEquals("now", Staleness.ageText(400))
    assertEquals("8 s ago", Staleness.ageText(8_100))
    assertEquals("59 s ago", Staleness.ageText(59_900))
    assertEquals("3 min ago", Staleness.ageText(190_000))
    assertEquals("2 h ago", Staleness.ageText(2 * 3_600_000L + 5))
  }

  @Test fun `as of the clock time of the last update`() {
    // 14:04:51 at UTC+0 and at UTC+2
    val t = ((14 * 60 + 4) * 60 + 51) * 1000L
    assertEquals("as of 14:04:51", Staleness.asOf(t, 0))
    assertEquals("as of 16:04:51", Staleness.asOf(t, 2 * 3_600_000L))
  }

  @Test fun `a stream is delayed when it is silent much longer than usual`() {
    assertFalse(Staleness.isDelayed(ageMs = 2_000, usualGapMs = 200))
    assertTrue(Staleness.isDelayed(ageMs = 8_100, usualGapMs = 200))
    // never before 3 s, however fast the stream usually is
    assertFalse(Staleness.isDelayed(ageMs = 2_900, usualGapMs = 10))
    // a slow stream is not delayed just for being slow
    assertFalse(Staleness.isDelayed(ageMs = 5_000, usualGapMs = 1_000))
    assertTrue(Staleness.isDelayed(ageMs = 9_000, usualGapMs = 1_000))
    // no history: only the 3 s floor
    assertTrue(Staleness.isDelayed(ageMs = 3_500, usualGapMs = null))
  }

  @Test fun `a stream with a heartbeat is delayed by a gap of two seconds`() {
    // the socket's own thresholds: floor 1.5 s, four usual gaps
    assertTrue(Staleness.isDelayed(ageMs = 2_000, usualGapMs = 300, floorMs = 1_500, factor = 4))
    assertFalse(Staleness.isDelayed(ageMs = 1_200, usualGapMs = 300, floorMs = 1_500, factor = 4))
    assertFalse(Staleness.isDelayed(ageMs = 2_000, usualGapMs = 600, floorMs = 1_500, factor = 4))
  }

  @Test fun `usual gap is the median of the last gaps`() {
    val gaps = UsualGap(window = 5)
    assertEquals(null, gaps.usualMs)
    listOf(100L, 300L, 200L, 9_000L, 200L).forEach { gaps.add(it) }
    assertEquals(200L, gaps.usualMs)
    // the window forgets the oldest
    gaps.add(250L); gaps.add(250L)
    assertEquals(250L, gaps.usualMs)
  }

  @Test fun `message rate over the last seconds`() {
    val rate = Rate(windowMs = 5_000)
    (0 until 40).forEach { rate.add(1_000L + it * 100L) } // 40 messages in 4 s
    assertEquals(8.0, rate.perSecond(now = 5_000L), 0.01)
    assertEquals(0.0, rate.perSecond(now = 20_000L), 0.0)
  }
}
