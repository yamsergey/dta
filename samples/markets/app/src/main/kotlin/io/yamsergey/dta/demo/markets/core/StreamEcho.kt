package io.yamsergey.dta.demo.markets.core

/**
 * How late the stream runs. Messages held on their way arrive at the usual pace, so their spacing says nothing: the app
 * pings the exchange, and the answer comes through the same stream. Only an exchange that has answered once is judged.
 */
class StreamEcho(private val lateMs: Long = 1_500) {
  private val out = LinkedHashMap<Int, Long>()
  private var lastMs: Long? = null

  /** How far behind the last answer was, when that is late; else 0. */
  val behindMs: Long @Synchronized get() = lastMs?.takeIf { it > lateMs } ?: 0

  @Synchronized fun sent(id: Int, now: Long) {
    out[id] = now
  }

  /** Answers come in the order asked: one that did not come before this one never will. */
  @Synchronized fun answered(id: Int, now: Long) {
    val at = out[id] ?: return
    lastMs = now - at
    out.keys.removeAll { it <= id }
  }

  @Synchronized fun late(now: Long): Boolean {
    if (lastMs == null) return false
    return behindMs > 0 || out.values.firstOrNull()?.let { now - it > lateMs } == true
  }

  @Synchronized fun reset() {
    out.clear()
    lastMs = null
  }
}
