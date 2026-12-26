package io.yamsergey.dta.sidekick.network

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Incoming WebSocket messages a script holds (`hold(ms)`): each is handed to the app its hold after its own arrival, from
 * a thread of DTA's, one connection's in the order they came. The reading thread goes on reading meanwhile. A message
 * that follows held ones waits behind them.
 */
internal class WsHolds(private val delivery: (connectionId: String) -> WsDelivery?) {

    private class Lane {
        val waiting = Object()
        var pending = 0
        @Volatile var broken = false
        val thread = ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()) { r -> Thread(r, "dta-ws-hold").apply { isDaemon = true } }
            .apply { allowCoreThreadTimeOut(true) }
    }

    private val lanes = ConcurrentHashMap<String, Lane>()

    fun busy(connectionId: String): Boolean = lanes[connectionId]?.let { synchronized(it.waiting) { it.pending > 0 } } == true

    /** True when [message] is taken to be delivered after [holdMs]; false when the connection's socket is not one DTA can deliver to. */
    fun take(connectionId: String, holdMs: Long, message: PushMessage, failed: (Throwable) -> Unit): Boolean {
        val to = delivery(connectionId)?.takeIf { it.alive() } ?: return false
        val lane = lanes.getOrPut(connectionId) { Lane() }
        val due = System.nanoTime() + holdMs * 1_000_000
        synchronized(lane.waiting) { lane.pending++ }
        lane.thread.execute {
            try {
                while (!lane.broken) {
                    val left = (due - System.nanoTime()) / 1_000_000
                    if (left <= 0) break
                    Thread.sleep(minOf(left, 50))
                }
                if (!lane.broken) WsPushGuard.during { to.deliver(message) }
            } catch (t: Throwable) {
                failed((t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t)
            } finally {
                synchronized(lane.waiting) { if (--lane.pending == 0) lane.waiting.notifyAll() }
            }
        }
        return true
    }

    /** The server's close waits behind the held messages, on the reading thread; never on the app's main thread. */
    fun drain(connectionId: String) {
        val lane = lanes[connectionId] ?: return
        if (runCatching { android.os.Looper.getMainLooper()?.thread === Thread.currentThread() }.getOrDefault(false)) return
        if (Thread.currentThread().name == "dta-ws-hold") return
        synchronized(lane.waiting) {
            while (lane.pending > 0 && !lane.broken) lane.waiting.wait(50)
        }
    }

    /** The connection broke: what is still held is lost with it, as data on its way would be. */
    fun discard(connectionId: String) {
        lanes.remove(connectionId)?.broken = true
    }
}
