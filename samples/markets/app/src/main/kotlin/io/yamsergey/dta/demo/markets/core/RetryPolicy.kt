package io.yamsergey.dta.demo.markets.core

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.ceil
import kotlin.math.min

/** `Retry-After`: seconds or an HTTP date; anything else is no answer. */
object RetryAfter {
  fun parse(header: String?, nowMs: Long): Long? {
    val v = header?.trim().orEmpty()
    if (v.isEmpty()) return null
    if (v.all { it in '0'..'9' }) return v.toLongOrNull()?.times(1000)
    return try {
      val at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
      maxOf(0L, at - nowMs)
    } catch (_: Exception) {
      null
    }
  }
}

/** When the app tries again by itself. */
object RetryPolicy {
  private const val BASE_MS = 2_000L
  private const val RECONNECT_CAP_MS = 30_000L
  private const val RATE_MIN_MS = 1_000L
  private const val RATE_MAX_MS = 120_000L
  const val MAX_RATE_LIMIT_RETRIES = 3

  private fun backoff(attempt: Int): Long = BASE_MS shl (attempt - 1).coerceIn(0, 20)

  /** The pause before WebSocket reconnect attempt N (1-based): 2, 4, 8, 16, then 30 s. */
  fun reconnectDelayMs(attempt: Int): Long = min(RECONNECT_CAP_MS, backoff(attempt))

  /** The pause before retrying a rate-limited request: what `Retry-After` says, else a growing pause; 1 s to 2 min. */
  fun rateLimitDelayMs(retryAfterMs: Long?, attempt: Int): Long = (retryAfterMs ?: backoff(attempt)).coerceIn(RATE_MIN_MS, RATE_MAX_MS)

  fun retriesRateLimit(attempt: Int): Boolean = attempt <= MAX_RATE_LIMIT_RETRIES

  /** HTTP 429, or the exchange's own rate-limit text in an answer with status 200. */
  fun isRateLimited(status: Int, exchangeErrors: List<String>): Boolean =
    status == 429 || exchangeErrors.any { it.contains("rate limit", ignoreCase = true) || it.contains("too many requests", ignoreCase = true) }

  fun countdown(remainingMs: Long): String = "${ceil(remainingMs.coerceAtLeast(0) / 1000.0).toLong()} s"
}
