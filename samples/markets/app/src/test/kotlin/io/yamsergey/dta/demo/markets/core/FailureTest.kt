package io.yamsergey.dta.demo.markets.core

import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FailureTest {
  @Test fun `timeout and dropped are told apart`() {
    assertEquals(Failure.Kind.TIMEOUT, Failure.kindOf(SocketTimeoutException("timeout")))
    assertEquals(Failure.Kind.TIMEOUT, Failure.kindOf(InterruptedIOException("timeout")))
    assertEquals(Failure.Kind.DROPPED, Failure.kindOf(SocketException("Connection reset")))
    assertEquals(Failure.Kind.DROPPED, Failure.kindOf(EOFException("\\n not found")))
    assertEquals(Failure.Kind.UNREACHABLE, Failure.kindOf(UnknownHostException("api.example")))
    assertEquals(Failure.Kind.UNREACHABLE, Failure.kindOf(ConnectException("Failed to connect")))
    assertEquals(Failure.Kind.DROPPED, Failure.kindOf(IOException("unexpected end of stream")))
  }

  @Test fun `titles say what happened`() {
    assertEquals("No answer in 10 s", Failure.title(Failure.Kind.TIMEOUT, status = null, timeoutMs = 10_000))
    assertEquals("Connection dropped", Failure.title(Failure.Kind.DROPPED, status = null, timeoutMs = 10_000))
    assertEquals("The exchange answered 503", Failure.title(Failure.Kind.HTTP, status = 503, timeoutMs = 10_000))
    assertEquals("Too many requests (429)", Failure.title(Failure.Kind.HTTP, status = 429, timeoutMs = 10_000))
  }

  @Test fun `details say what is shown instead`() {
    assertEquals("The request timed out. Showing the chart from 14:02.", Failure.detail(Failure.Kind.TIMEOUT, null, "the chart", "14:02"))
    assertEquals("The connection closed before the answer came.", Failure.detail(Failure.Kind.DROPPED, null, null, null))
    assertEquals("Service unavailable. Live price still updates.", Failure.detail(Failure.Kind.HTTP, 503, null, null, liveStillUpdates = true))
  }

  @Test fun `offline only after several connection failures in a row`() {
    val policy = OfflinePolicy(threshold = 3)
    assertFalse(policy.record(Failure.Kind.DROPPED))
    assertFalse(policy.record(Failure.Kind.UNREACHABLE))
    assertTrue(policy.record(Failure.Kind.DROPPED))
    assertTrue(policy.offline)
    // one success ends it
    policy.success()
    assertFalse(policy.offline)
  }

  @Test fun `an answer from the exchange or a timeout does not mean offline`() {
    val policy = OfflinePolicy(threshold = 2)
    assertFalse(policy.record(Failure.Kind.DROPPED))
    assertFalse(policy.record(Failure.Kind.HTTP))
    assertFalse(policy.record(Failure.Kind.DROPPED))
    assertFalse(policy.record(Failure.Kind.TIMEOUT))
    assertFalse(policy.offline)
  }
}
