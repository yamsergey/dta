package io.yamsergey.dta.demo.markets.data

import io.yamsergey.dta.demo.markets.core.Failure
import io.yamsergey.dta.demo.markets.core.Kraken
import io.yamsergey.dta.demo.markets.core.NetLine
import io.yamsergey.dta.demo.markets.core.NetworkLine
import io.yamsergey.dta.demo.markets.core.RetryAfter
import io.yamsergey.dta.demo.markets.core.RetryPolicy
import io.yamsergey.dta.demo.markets.core.UsualGap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Why the last call did not give data: what the card says and the request it shows small. */
data class FetchError(
  val kind: Failure.Kind,
  val status: Int?,
  val exchange: String?,
  val requestLine: String,
  val ms: Long,
  val timeoutMs: Long,
)

/** One resource of the app as the screens see it: its data, whether a call is running and how far it is, what the last call came to. */
data class Fetch<T>(
  val data: T? = null,
  val dataAt: Long = 0,
  /** The request [data] answered. */
  val dataPath: String? = null,
  val running: Boolean = false,
  val startedAt: Long = 0,
  val status: Int? = null,
  val loaded: Long = 0,
  val total: Long? = null,
  val perSec: Long = 0,
  val lastStatus: Int? = null,
  val lastMs: Long = 0,
  val lastBytes: Long = 0,
  val lastAt: Long = 0,
  val error: FetchError? = null,
  val retryAt: Long? = null,
  val usualMs: Long? = null,
  /** What has come of a body that is still coming, as far as it parses (the chart draws as it arrives). */
  val partial: T? = null,
) {
  /** The line under the card for the state it is in at [now]. */
  fun line(now: Long): NetLine? = when {
    running && status != null && loaded > 0 && (now - startedAt) > SLOW_AFTER_MS -> NetworkLine.loading(status, loaded, total, perSec)
    running && (now - startedAt) > SLOW_AFTER_MS -> NetworkLine.waiting(now - startedAt, usualMs)
    running -> null
    error != null -> NetLine(error.requestLine, tone = NetLine.Tone.BAD)
    lastStatus != null -> NetworkLine.done(lastStatus, lastMs, lastBytes)
    else -> null
  }

  companion object {
    /** A call is "slow" to the user after this long. */
    const val SLOW_AFTER_MS = 800L
  }
}

/** The first call that came to something. A state nobody has started yet does not count: [Loader.load] only queues the call. */
suspend fun <T> Flow<Fetch<T>>.finished(): Fetch<T> = first { !it.running && (it.data != null || it.error != null) }

/** The first data, however many calls it takes (a failed one is tried again). */
suspend fun <T : Any> Flow<Fetch<T>>.arrived(): T = mapNotNull { it.data }.first()

/**
 * Loads one resource: a GET on the exchange, parsed. The old data stays while a call runs or fails; a rate limit is retried
 * by itself after Retry-After; every other failure waits for the user's Try again.
 */
class Loader<T>(
  private val net: Net,
  private val scope: CoroutineScope,
  private val timeoutMs: () -> Long,
  private val parse: (String) -> T,
  private val partialParse: ((String) -> T?)? = null,
) {
  val state = MutableStateFlow(Fetch<T>())
  private var job: Job? = null
  private val usual = UsualGap(window = 15)
  private var lastPath: String? = null

  fun load(pathQuery: String) {
    lastPath = pathQuery
    job?.cancel()
    job = scope.launch { run(pathQuery) }
  }

  /** Forget the data (another pair opened): nothing of the old one stays on screen. */
  fun clear() {
    job?.cancel()
    state.value = Fetch()
  }

  /** Try again, with the same request. */
  fun retry() {
    lastPath?.let(::load)
  }

  /** The user gave up waiting: the old data stays, no error. */
  fun cancel() {
    job?.cancel()
    state.update { it.copy(running = false, retryAt = null) }
  }

  private fun requestLine(path: String, outcome: String, ms: Long, timeout: Boolean) =
    NetworkLine.request("GET", path, outcome, if (timeout) timeoutMs() else ms, timeout)

  private suspend fun run(path: String) {
    var attempt = 0
    while (true) {
      val started = System.currentTimeMillis()
      state.update { it.copy(running = true, startedAt = started, status = null, loaded = 0, total = null, perSec = 0, error = null, retryAt = null, usualMs = usual.usualMs, partial = null) }
      val result = net.get(path) { status, loaded, total, perSec, partial ->
        val part = partialParse?.let { f -> try { f(partial()) } catch (_: Exception) { null } }
        state.update { it.copy(status = status, loaded = loaded, total = total, perSec = perSec, partial = part ?: it.partial) }
      }
      val now = System.currentTimeMillis()
      when (result) {
        is NetResult.Failed -> {
          net.failed(result.kind)
          val timeout = result.kind == Failure.Kind.TIMEOUT
          val outcome = if (timeout) "timeout" else if (result.kind == Failure.Kind.UNREACHABLE) "unreachable" else "dropped"
          fail(FetchError(result.kind, null, null, requestLine(path, outcome, result.ms, timeout), result.ms, timeoutMs()))
          return
        }
        is NetResult.Answer -> {
          net.succeeded()
          val errors = Kraken.errors(result.body)
          if (RetryPolicy.isRateLimited(result.status, errors)) {
            attempt++
            val error = FetchError(Failure.Kind.HTTP, 429, null, requestLine(path, "429", result.ms, false), result.ms, timeoutMs())
            if (!RetryPolicy.retriesRateLimit(attempt)) { fail(error); return }
            val wait = RetryPolicy.rateLimitDelayMs(RetryAfter.parse(result.retryAfter, now), attempt)
            state.update { it.copy(running = false, error = error, retryAt = now + wait, lastStatus = 429, lastMs = result.ms, lastBytes = result.bytes, lastAt = now) }
            delay(wait)
            continue
          }
          if (result.status !in 200..299) {
            fail(FetchError(Failure.Kind.HTTP, result.status, null, requestLine(path, result.status.toString(), result.ms, false), result.ms, timeoutMs()), result)
            return
          }
          if (errors.isNotEmpty()) {
            fail(FetchError(Failure.Kind.HTTP, result.status, errors.first(), requestLine(path, "200 ${errors.first()}", result.ms, false), result.ms, timeoutMs()), result)
            return
          }
          val data = try { parse(result.body) } catch (e: Exception) {
            fail(FetchError(Failure.Kind.HTTP, result.status, "Unreadable answer", requestLine(path, "unreadable", result.ms, false), result.ms, timeoutMs()), result)
            return
          }
          usual.add(result.ms)
          state.update {
            it.copy(
              data = data, dataAt = now, dataPath = path, running = false, error = null, retryAt = null, partial = null,
              lastStatus = result.status, lastMs = result.ms, lastBytes = result.bytes, lastAt = now,
            )
          }
          return
        }
      }
    }
  }

  private fun fail(error: FetchError, answer: NetResult.Answer? = null) {
    state.update {
      it.copy(
        running = false, error = error, retryAt = null,
        lastStatus = answer?.status ?: it.lastStatus, lastMs = answer?.ms ?: error.ms, lastBytes = answer?.bytes ?: it.lastBytes,
        lastAt = System.currentTimeMillis(),
      )
    }
  }
}
