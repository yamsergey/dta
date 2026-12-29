package io.yamsergey.dta.demo.markets.core

import kotlin.test.Test
import kotlin.test.assertEquals

class NetworkLineTest {
  @Test fun `sizes in B KB and MB`() {
    assertEquals("812 B", NetworkLine.size(812))
    assertEquals("4.2 KB", NetworkLine.size(4300))
    assertEquals("41 KB", NetworkLine.size(41 * 1024L + 100))
    assertEquals("1.3 MB", NetworkLine.size((1.3 * 1024 * 1024).toLong()))
  }

  @Test fun `durations in ms and seconds`() {
    assertEquals("182 ms", NetworkLine.duration(182))
    assertEquals("2.4 s", NetworkLine.duration(2400))
    assertEquals("10.0 s", NetworkLine.duration(10_000))
  }

  @Test fun `finished request`() {
    assertEquals("HTTP 200 · 182 ms · 41 KB", NetworkLine.done(200, 182, 41 * 1024L).text)
  }

  @Test fun `waiting names the elapsed and the usual time`() {
    assertEquals("HTTP … waiting 2.4 s (usually 0.2 s)", NetworkLine.waiting(2400, 200).text)
    assertEquals("HTTP … waiting 2.4 s", NetworkLine.waiting(2400, null).text)
  }

  @Test fun `loading names bytes speed and time left`() {
    val line = NetworkLine.loading(200, 48 * 1024L, 132 * 1024L, 12 * 1024L)
    assertEquals("HTTP 200 · 48 KB of 132 KB · 12 KB/s", line.text)
    assertEquals("~7 s left", line.trailing)
    assertEquals(48f / 132f, line.progress!!, 0.001f)
  }

  @Test fun `loading without a total has no progress and no time left`() {
    val line = NetworkLine.loading(200, 48 * 1024L, null, 12 * 1024L)
    assertEquals("HTTP 200 · 48 KB · 12 KB/s", line.text)
    assertEquals(null, line.trailing)
    assertEquals(null, line.progress)
  }

  @Test fun `websocket line`() {
    assertEquals("WebSocket · 8 msg/s · last 0.2 s ago", NetworkLine.socket(8.0, 200, null).text)
    assertEquals("WebSocket · 0.5 msg/s · last 1.0 s ago", NetworkLine.socket(0.5, 1000, null).text)
  }

  @Test fun `delayed websocket shows what is usual`() {
    assertEquals(
      "WebSocket · 0 msg/s · last 8.1 s ago (usually 0.2 s)",
      NetworkLine.socket(0.0, 8100, 200).text,
    )
  }

  @Test fun `a usual time under a tenth of a second is said in milliseconds`() {
    assertEquals("WebSocket · 0 msg/s · last 8.1 s ago (usually 20 ms)", NetworkLine.socket(0.0, 8100, 20).text)
    assertEquals("HTTP … waiting 2.4 s (usually 4 ms)", NetworkLine.waiting(2400, 4).text)
  }

  @Test fun `request line of an error card`() {
    assertEquals("GET /0/public/OHLC?pair=XBTUSD · 503 · 4 ms", NetworkLine.request("GET", "/0/public/OHLC?pair=XBTUSD", "503", 4))
    assertEquals("GET /0/public/OHLC · timeout 10.0 s", NetworkLine.request("GET", "/0/public/OHLC", "timeout", 10_000, timeout = true))
  }

  @Test fun `a stream that runs late says how far behind it is`() {
    assertEquals("WebSocket · 8 msg/s · last 0.2 s ago · 2.0 s behind", NetworkLine.socket(8.0, 200, null, behindMs = 2_000).text)
    assertEquals(NetLine.Tone.WARN, NetworkLine.socket(8.0, 200, null, behindMs = 2_000).tone)
  }
}
