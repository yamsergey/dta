package io.yamsergey.dta.demo.markets.core

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToLong

/** What a card's network line says: the text, an optional trailing note and, while loading, how far it is. */
data class NetLine(
  val text: String,
  val trailing: String? = null,
  val progress: Float? = null,
  val tone: Tone = Tone.NORMAL,
) {
  enum class Tone { NORMAL, WARN, BAD }
}

/** The line under every card: status, time and size of a request; rate and age of the WebSocket (FR-075). */
object NetworkLine {
  private fun f1(v: Double) = String.format(Locale.ROOT, "%.1f", v)

  fun size(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> {
      val kb = bytes / 1024.0
      if (kb < 10) "${f1(kb)} KB" else "${kb.roundToLong()} KB"
    }
    else -> "${f1(bytes / 1024.0 / 1024.0)} MB"
  }

  fun duration(ms: Long): String = if (ms < 1000) "$ms ms" else "${f1(ms / 1000.0)} s"

  private fun secs(ms: Long) = "${f1(ms / 1000.0)} s"

  /** What is usual, often some milliseconds: in seconds it read "0.0 s". */
  private fun usually(ms: Long) = " (usually ${if (ms < 100) duration(ms) else secs(ms)})"

  fun done(status: Int, ms: Long, bytes: Long) = NetLine("HTTP $status · ${duration(ms)} · ${size(bytes)}")

  /** A request that has not answered yet (a delay rule shows here), with what is usual for it. */
  fun waiting(elapsedMs: Long, usualMs: Long?): NetLine {
    val usual = usualMs?.let(::usually).orEmpty()
    return NetLine("HTTP … waiting ${secs(elapsedMs)}$usual", tone = NetLine.Tone.WARN)
  }

  /** A body that is still coming (a slow-network rule shows here). */
  fun loading(status: Int, loaded: Long, total: Long?, bytesPerSec: Long): NetLine {
    val speed = if (bytesPerSec > 0) " · ${size(bytesPerSec)}/s" else ""
    if (total == null || total <= 0) return NetLine("HTTP $status · ${size(loaded)}$speed", tone = NetLine.Tone.WARN)
    val left = if (bytesPerSec > 0 && total > loaded) "~${ceil((total - loaded).toDouble() / bytesPerSec).toLong()} s left" else null
    return NetLine(
      "HTTP $status · ${size(loaded)} of ${size(total)}$speed",
      trailing = left,
      progress = (loaded.toFloat() / total).coerceIn(0f, 1f),
      tone = NetLine.Tone.WARN,
    )
  }

  fun socket(perSecond: Double, lastAgeMs: Long, usualGapMs: Long?, behindMs: Long = 0): NetLine {
    val rate = when {
      perSecond >= 1 -> perSecond.roundToLong().toString()
      perSecond > 0 -> f1(perSecond)
      else -> "0"
    }
    val usual = usualGapMs?.let(::usually).orEmpty()
    val behind = if (behindMs > 0) " · ${secs(behindMs)} behind" else ""
    val late = usualGapMs != null || behindMs > 0
    return NetLine("WebSocket · $rate msg/s · last ${secs(lastAgeMs)} ago$usual$behind", tone = if (late) NetLine.Tone.WARN else NetLine.Tone.NORMAL)
  }

  /** The request of an error card, small: method, path, outcome and time. */
  fun request(method: String, pathQuery: String, outcome: String, ms: Long, timeout: Boolean = false): String =
    if (timeout) "$method $pathQuery · $outcome ${duration(ms)}" else "$method $pathQuery · $outcome · ${duration(ms)}"
}
