package io.yamsergey.dta.demo.markets.data

import io.yamsergey.dta.demo.markets.core.Failure
import io.yamsergey.dta.demo.markets.core.Kraken
import io.yamsergey.dta.demo.markets.core.OfflinePolicy
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer

/** What one call came to. */
sealed interface NetResult {
  val ms: Long
  data class Answer(val status: Int, val body: String, val bytes: Long, val retryAfter: String?, override val ms: Long) : NetResult
  data class Failed(val kind: Failure.Kind, override val ms: Long) : NetResult
}

/** The HTTP side of the app: one OkHttp client, a call at a time reported as it loads, and the offline count. */
class Net(private val timeoutMs: () -> Long) {
  val client: OkHttpClient = OkHttpClient.Builder().build()
  private val offlinePolicy = OfflinePolicy()

  val offline: Boolean @Synchronized get() = offlinePolicy.offline

  /** Called by every kind of traffic; returns true when this makes the app offline. */
  @Synchronized fun failed(kind: Failure.Kind): Boolean = offlinePolicy.record(kind)

  @Synchronized fun succeeded() = offlinePolicy.success()

  /** A GET of [pathQuery] on the exchange; [onProgress] gets status, bytes so far, the total if known, bytes per second. */
  suspend fun get(pathQuery: String, onProgress: (status: Int, loaded: Long, total: Long?, perSec: Long, partial: () -> String) -> Unit = { _, _, _, _, _ -> }): NetResult =
    withContext(Dispatchers.IO) {
      val started = System.currentTimeMillis()
      val request = Request.Builder()
        .url(Kraken.REST + pathQuery)
        .header("Accept-Encoding", "identity") // so Content-Length is the size that comes over the wire
        .header("User-Agent", "dta-demo-markets")
        .build()
      val call = client.newBuilder().callTimeout(timeoutMs(), TimeUnit.MILLISECONDS).build().newCall(request)
      val handle = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
      try {
        call.execute().use { response ->
          val total = response.body.contentLength().takeIf { it >= 0 }
          val source = response.body.source()
          val buffer = Buffer()
          var loaded = 0L
          var firstByteAt = 0L
          var reportedAt = 0L
          while (true) {
            currentCoroutineContext().ensureActive()
            val n = source.read(buffer, 8192)
            if (n == -1L) break
            val now = System.currentTimeMillis()
            if (firstByteAt == 0L) firstByteAt = now
            loaded += n
            if (now - reportedAt >= 100) {
              reportedAt = now
              val perSec = if (now > firstByteAt) loaded * 1000 / (now - started) else 0L
              onProgress(response.code, loaded, total, perSec) { buffer.snapshot().utf8() }
            }
          }
          val ms = System.currentTimeMillis() - started
          NetResult.Answer(response.code, buffer.readUtf8(), loaded, response.header("Retry-After"), ms)
        }
      } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        NetResult.Failed(Failure.kindOf(e), System.currentTimeMillis() - started)
      } finally {
        handle.dispose()
      }
    }
}
