package io.yamsergey.dta.sidekick.layout

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import io.yamsergey.dta.protocol.layout.LayoutChanged
import io.yamsergey.dta.protocol.layout.LeaseAnswer
import io.yamsergey.dta.protocol.layout.ScreenSignal
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.MethodRegistry
import io.yamsergey.dta.sidekick.layout.compose.ComposeChangeCounter
import io.yamsergey.dta.sidekick.layout.compose.ComposePresence
import io.yamsergey.dta.sidekick.layout.compose.RecomposerReader
import io.yamsergey.dta.shim.ShimReflect
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Feature 057: the lease and the coalescing of "the screen changed", pure (no Android). Marks
 * are cheap (one atomic OR) so main-thread listeners only call [mark]; [tick] runs elsewhere.
 */
class ScreenSignalCore(
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxLeaseMs: Long = ScreenSignal.MAX_LEASE_MS,
    private val minGapMs: Long = ScreenSignal.MIN_GAP_MS,
) {
    enum class Reason(val bit: Int, val label: String) { LAYOUT(1, "layout"), WINDOWS(2, "windows"), COMPOSE(4, "compose") }

    @Volatile var until = 0L
        private set
    /** D-307: the reasons marked since the last notice and the time of the latest mark, one value, so a notice takes both together. */
    private class Marks(val bits: Int, val at: Long)
    private val pending = java.util.concurrent.atomic.AtomicReference(Marks(0, 0L))
    @Volatile private var lastSent = Long.MIN_VALUE / 2

    val leased: Boolean get() = clock() < until

    /** Arms or renews until now + [ms] (capped); 0 stops. True when this armed a watch that was off. */
    @Synchronized
    fun lease(ms: Long): Boolean {
        val was = leased
        until = if (ms <= 0) 0 else clock() + ms.coerceAtMost(maxLeaseMs)
        if (!was) pending.set(Marks(0, 0L))
        return !was && leased
    }

    /** [at] is when the change happened, or, for one found by a scan, when it was seen to be there (at or before a capture's look). Cheap: one compare-and-set. */
    fun mark(reason: Reason, at: Long = clock()) {
        if (until != 0L) pending.updateAndGet { Marks(it.bits or reason.bit, maxOf(it.at, at)) }
    }

    /** The notice to send now, if anything changed and the last one is old enough. Its time is the latest change's, not now. */
    fun tick(): LayoutChanged? {
        if (!leased) { pending.set(Marks(0, 0L)); return null }
        val now = clock()
        if (now - lastSent < minGapMs) return null
        val taken = pending.getAndSet(Marks(0, 0L))
        if (taken.bits == 0) return null
        lastSent = now
        return LayoutChanged(taken.at, Reason.entries.filter { taken.bits and it.bit != 0 }.map { it.label })
    }
}

/**
 * Feature 057: the app method [ScreenSignal.METHOD] and what it runs while leased: a
 * global-layout listener on each window root (roots compared every 500 ms on the main thread),
 * a Recomposer change count (read by the ticker) when Compose is present, and a ticker that publishes
 * [ScreenSignal.APP_EVENT]. When the lease ends every listener is removed.
 */
class ScreenSignalWatch(
    private val publish: (String, JsonElement?) -> Unit,
    private val presence: ComposePresence = ComposePresence(),
    // D-307: one clock for the signal and the capture answer's look: elapsedRealtime (the user cannot set it).
    private val core: ScreenSignalCore = ScreenSignalCore(clock = android.os.SystemClock::elapsedRealtime),
) {
    private val main = Handler(Looper.getMainLooper())
    private val roots = HashMap<View, ViewTreeObserver.OnGlobalLayoutListener>()
    @Volatile private var ticker: Thread? = null
    // D-184: Compose is "a Recomposer applied changes". One counter for the ticker and for a capture's settle (poll is synchronized).
    private val composeChanges: ComposeChangeCounter? by lazy { if (presence.composePresent) ComposeChangeCounter(RecomposerReader::read) else null }

    /**
     * D-307: called on the main thread at the end of a capture's read, just before the device's clock is read for `lookedAtMs`: the roots and the
     * Compose count are looked at once, so a change they only show at the next poll is already marked, stamped at or before the look. The
     * marks stay pending (another client that has not seen the change still gets its notice).
     */
    fun settleBeforeLook() {
        if (!core.leased) return
        val t0 = System.nanoTime()
        guard { scanRoots() }
        if (composeChanges?.poll() == true) core.mark(ScreenSignalCore.Reason.COMPOSE)
        Log.d(TAG, "settle before look took ${(System.nanoTime() - t0) / 1000} us")
    }

    fun install(registry: MethodRegistry) {
        registry.register(ScreenSignal.METHOD) { ctx ->
            val ms = ctx.params?.get("leaseMs")?.jsonPrimitive?.longOrNull ?: 10_000L
            if (core.lease(ms)) start()
            DtaJson.encodeToJsonElement(LeaseAnswer.serializer(), LeaseAnswer(core.leased, core.until, listOfNotNull("views", "compose".takeIf { presence.composePresent })))
        }
    }

    @Synchronized
    private fun start() {
        if (ticker?.isAlive == true) return
        ticker = Thread({ run() }, "dta-screen-signal").apply { isDaemon = true; start() }
    }

    private fun run() {
        main.post { guard { scanRoots() } }
        var n = 0
        while (core.leased) {
            try { Thread.sleep(TICK_MS) } catch (_: InterruptedException) { break }
            if (++n % 2 == 0) main.post { guard { scanRoots() } }
            if (composeChanges?.poll() == true) core.mark(ScreenSignalCore.Reason.COMPOSE)
            core.tick()?.let {
                // D-307: the notice's change time and when it went out (adb logcat -s DtaScreenSignal): the lag a late stamp would have had.
                Log.d(TAG, "notice at=${it.at} reasons=${it.reasons} sent=${android.os.SystemClock.elapsedRealtime()}")
                publish(ScreenSignal.APP_EVENT, DtaJson.encodeToJsonElement(LayoutChanged.serializer(), it))
            }
        }
        main.post { guard { detach() } }
    }

    /** Main thread: new roots get a listener (a window appeared), gone ones are forgotten. */
    private fun scanRoots() {
        if (!core.leased) return
        val now = currentRoots().toSet()
        var changed = false
        (roots.keys - now).forEach { v -> roots.remove(v)?.let { l -> runCatching { v.viewTreeObserver.removeOnGlobalLayoutListener(l) } }; changed = true }
        (now - roots.keys).forEach { v ->
            val l = ViewTreeObserver.OnGlobalLayoutListener { core.mark(ScreenSignalCore.Reason.LAYOUT) }
            v.viewTreeObserver.addOnGlobalLayoutListener(l)
            roots[v] = l
            changed = true
        }
        if (changed) core.mark(ScreenSignalCore.Reason.WINDOWS)
    }

    private fun detach() {
        roots.forEach { (v, l) -> runCatching { v.viewTreeObserver.removeOnGlobalLayoutListener(l) } }
        roots.clear()
    }

    @Suppress("UNCHECKED_CAST")
    private fun currentRoots(): List<View> = runCatching {
        val wmg = Class.forName("android.view.WindowManagerGlobal")
        val global = ShimReflect.call(wmg, null, "getInstance") ?: return emptyList()
        (ShimReflect.field(global, "mViews") as? List<View>)?.toList().orEmpty()
    }.getOrDefault(emptyList())

    private inline fun guard(block: () -> Unit) {
        try { block() } catch (t: Throwable) { Log.w(TAG, "screen signal: ${t.javaClass.simpleName}: ${t.message}") }
    }

    private companion object {
        const val TAG = "DtaScreenSignal"
        const val TICK_MS = 250L
    }
}
