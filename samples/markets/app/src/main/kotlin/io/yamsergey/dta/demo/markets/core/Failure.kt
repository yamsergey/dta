package io.yamsergey.dta.demo.markets.core

import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException

/** What went wrong with a request, told apart the way the cards say it. */
object Failure {
  enum class Kind { TIMEOUT, DROPPED, UNREACHABLE, HTTP }

  fun kindOf(e: Throwable): Kind = when (e) {
    is UnknownHostException, is ConnectException, is NoRouteToHostException -> Kind.UNREACHABLE
    is InterruptedIOException -> Kind.TIMEOUT // SocketTimeoutException is one, and so is the call timeout
    else -> Kind.DROPPED
  }

  fun title(kind: Kind, status: Int?, timeoutMs: Long): String = when (kind) {
    Kind.TIMEOUT -> "No answer in ${timeoutMs / 1000} s"
    Kind.DROPPED -> "Connection dropped"
    Kind.UNREACHABLE -> "Can't reach the exchange"
    Kind.HTTP -> if (status == 429) "Too many requests (429)" else "The exchange answered $status"
  }

  private fun meaning(status: Int?): String = when (status) {
    429 -> "Too many requests"
    500 -> "Server error"
    502 -> "Bad gateway"
    503 -> "Service unavailable"
    504 -> "Gateway timeout"
    404 -> "Not found"
    else -> "Something went wrong"
  }

  /** The second line; [what] and [since] name what the screen shows instead ("the chart", "14:02"). */
  fun detail(kind: Kind, status: Int?, what: String?, since: String?, liveStillUpdates: Boolean = false): String {
    val shown = if (what != null && since != null) " Showing $what from $since." else ""
    return when (kind) {
      Kind.TIMEOUT -> "The request timed out.$shown"
      Kind.DROPPED -> "The connection closed before the answer came.$shown"
      Kind.UNREACHABLE -> "The exchange can't be reached from here.$shown"
      Kind.HTTP -> "${meaning(status)}.${if (liveStillUpdates) " Live price still updates." else ""}$shown"
    }
  }

  /** The second line of the card that retries by itself; [what] and [since] name what the screen keeps showing. */
  fun retryDetail(countdown: String, what: String?, since: String?): String =
    "Retrying by itself in $countdown" + if (what != null && since != null) ". Showing $what from $since." else ""

  /** [retryDetail] for a chart, naming the ranges as [chartDetail] does. */
  fun chartRetry(countdown: String, since: String?, chosen: Range, kept: Range?): String {
    if (kept == null || kept == chosen) return retryDetail(countdown, if (kept != null) "the chart" else null, since)
    return "${chosen.label} did not load. " + retryDetail(countdown, "the ${kept.label} chart", since)
  }

  /** The second line of a chart that did not load: when the chart still on screen is another range's, both are named. */
  fun chartDetail(kind: Kind, status: Int?, since: String?, chosen: Range, kept: Range?): String {
    if (kept == null || kept == chosen) return detail(kind, status, if (kept != null) "the chart" else null, since, liveStillUpdates = true)
    return "${chosen.label} did not load. " + detail(kind, status, "the ${kept.label} chart", since, liveStillUpdates = true)
  }
}

/** Offline: several calls in a row failed at the connection, none was answered. An answer or a timeout ends the count. */
class OfflinePolicy(private val threshold: Int = 3) {
  private var failures = 0

  val offline: Boolean get() = failures >= threshold

  fun record(kind: Failure.Kind): Boolean {
    failures = if (kind == Failure.Kind.DROPPED || kind == Failure.Kind.UNREACHABLE) failures + 1 else 0
    return offline
  }

  fun success() {
    failures = 0
  }
}
