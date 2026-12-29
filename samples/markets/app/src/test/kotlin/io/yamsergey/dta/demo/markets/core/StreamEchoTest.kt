package io.yamsergey.dta.demo.markets.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Messages that arrive at the usual pace but late: told by how long the exchange's answer to a ping takes. */
class StreamEchoTest {
  private val echo = StreamEcho()

  private fun answeredAfter(id: Int, at: Long, ms: Long) {
    echo.sent(id, at)
    echo.answered(id, at + ms)
  }

  @Test fun `a quick answer is not late`() {
    answeredAfter(1, 1_000, 120)
    assertFalse(echo.late(2_000))
    assertEquals(0L, echo.behindMs)
  }

  @Test fun `held messages stay late while every answer is late, and no longer after`() {
    answeredAfter(1, 1_000, 100)
    answeredAfter(2, 3_000, 2_100)
    assertTrue(echo.late(5_200))
    assertTrue(echo.late(9_000))
    assertEquals(2_100L, echo.behindMs)
    answeredAfter(3, 10_000, 90)
    assertFalse(echo.late(10_100))
    assertEquals(0L, echo.behindMs)
  }

  @Test fun `an answer that is still out is late`() {
    answeredAfter(1, 1_000, 100)
    echo.sent(2, 3_000)
    assertFalse(echo.late(4_000))
    assertTrue(echo.late(5_000))
  }

  @Test fun `an exchange that never answers says nothing`() {
    echo.sent(1, 1_000)
    assertFalse(echo.late(60_000))
  }

  @Test fun `an answer that was lost is forgotten once a later one arrives`() {
    answeredAfter(1, 1_000, 100)
    echo.sent(2, 3_000)
    answeredAfter(3, 5_000, 100)
    assertFalse(echo.late(60_000))
  }

  @Test fun `a new connection starts over`() {
    answeredAfter(1, 1_000, 5_000)
    echo.reset()
    assertFalse(echo.late(7_000))
    assertEquals(0L, echo.behindMs)
  }

  @Test fun `the ping and its answer`() {
    assertEquals("""{"method":"ping","req_id":7}""", Kraken.ping(7))
    assertEquals(Kraken.Socket.Pong(7), Kraken.parseSocket("""{"method":"pong","req_id":7,"time_in":"2026-12-27T00:00:00.000Z"}"""))
  }
}
