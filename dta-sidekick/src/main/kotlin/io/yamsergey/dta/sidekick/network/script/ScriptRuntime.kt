package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptList
import io.yamsergey.dta.protocol.network.ScriptLogLevel
import io.yamsergey.dta.protocol.network.ScriptLogLine
import io.yamsergey.dta.protocol.network.ScriptLogPage
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.ScriptSummary
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * One script of the list (protocol 4): its source, whether it runs, its counters of this
 * process run and — while enabled — its compiled form. Replacing a script (same id) makes a
 * new entry, so only that script's counters start again.
 */
class ScriptEntry internal constructor(
    val id: String,
    val name: String,
    val origin: ScriptOrigin,
    val source: String,
    val installedAtMs: Long,
) {
    val ref = ScriptRef(id, name, origin)

    @Volatile
    var enabled: Boolean = true
        internal set

    @Volatile
    internal var compiled: CompiledScript? = null

    /** Handlers the script defines, known from its last compile (also while disabled). */
    @Volatile
    var handlers: List<ScriptHandler> = emptyList()
        internal set

    /** False when the script will not survive a restart (storage unavailable). */
    @Volatile
    var persisted: Boolean = false
        internal set

    /** Why the script cannot apply (hooks unavailable, persisted script no longer compiles). */
    @Volatile
    var unavailable: String? = null
        internal set

    internal val invocations = AtomicLong()
    internal val changes = AtomicLong()
    internal val errors = AtomicLong()

    internal fun info(withSource: Boolean) = ScriptInfo(
        id = id, name = name, origin = origin, enabled = enabled, installedAtMs = installedAtMs, persisted = persisted,
        handlers = handlers, invocations = invocations.get(), changes = changes.get(), errors = errors.get(),
        unavailable = unavailable, source = if (withSource) source else null,
    )
}

/**
 * Owner of the network scripts of this process (constitution II: one lifecycle): the list in
 * run order, add/replace/enable/remove/clear, per-script counters and the script log. With no
 * enabled script, [current] is a single volatile read — the whole cost of intervention on the
 * network path (FR-024).
 */
class ScriptRuntime(
    private val clock: () -> Long = System::currentTimeMillis,
    private val logCapacity: Int = 1000,
    /** Runs the scripts' timers (feature 020); its thread starts with the first timer. */
    private val timers: io.yamsergey.dta.sidekick.util.TaskScheduler = io.yamsergey.dta.sidekick.util.ThreadScheduler("dta-script-timers"),
) {
    private val entries = ArrayList<ScriptEntry>()

    @Volatile
    private var chain: ScriptChain? = null

    @Volatile
    private var byId: Map<String, ScriptEntry> = emptyMap()

    /** Told when a script's counters of changes or errors moved (the hit count of a rule); the owner of the push coalesces it. */
    @Volatile
    var onCounters: (() -> Unit)? = null
    /** Told the id of a next-request rule that has had its hit, on the thread of the call: the owner turns it off. */
    var onSpent: ((String) -> Unit)? = null

    /** Where the scripts' pushes go (feature 020): set once the process's WebSocket capture runs. */
    @Volatile
    var host: ScriptHost? = null

    private val lines = ArrayDeque<ScriptLogLine>()
    private var nextSeq = 0L
    private val random = SecureRandom()

    /** The enabled scripts as one chain, or null when none runs. Adapters capture it at the start of a call (FR-015). */
    fun current(): ScriptChain? = chain

    /**
     * Compiles [source] and adds it to the list, or replaces the script with [id] in place (its counters start again).
     * An invalid script throws and leaves the list as it was. A disabled script is compiled to be checked, then kept idle.
     */
    @Synchronized
    fun install(
        source: String,
        id: String? = null,
        name: String = "script",
        origin: ScriptOrigin = ScriptOrigin.USER,
        enabled: Boolean = true,
        installedAtMs: Long = clock(),
    ): ScriptInfo {
        val scriptId = id ?: newId()
        val entry = ScriptEntry(scriptId, name, origin, source, installedAtMs)
        compile(entry)
        entry.enabled = enabled
        if (!enabled) entry.release()
        val at = entries.indexOfFirst { it.id == scriptId }
        if (at >= 0) {
            entries[at].release()
            entries[at] = entry
        } else {
            entries += entry
        }
        publish()
        return entry.info(withSource = false)
    }

    private fun compile(entry: ScriptEntry) {
        val compiled = ScriptEngine.compile(entry.source, entry.id, host = { host }, scheduler = timers) { level, handler, message ->
            // Timer and push failures arrive here, not through account(): count them as errors.
            if (level == ScriptLogLevel.ERROR) entry.errors.incrementAndGet()
            log(level, handler, null, message, entry.id)
        }
        entry.compiled = compiled
        entry.handlers = ScriptHandler.entries.filter { it in compiled.handlers }
    }

    /** Turns a script on or off; null for an unknown id. Turning on compiles it afresh (its timers start); turning off stops them. */
    @Synchronized
    fun setEnabled(id: String, on: Boolean): ScriptInfo? {
        val entry = entries.firstOrNull { it.id == id } ?: return null
        if (entry.enabled == on) return entry.info(withSource = false)
        if (on) {
            if (entry.unavailable == null) compile(entry)
            entry.enabled = true
        } else {
            entry.enabled = false
            entry.release()
        }
        publish()
        return entry.info(withSource = false)
    }

    @Synchronized
    fun remove(id: String): Boolean {
        val at = entries.indexOfFirst { it.id == id }
        if (at < 0) return false
        entries.removeAt(at).release()
        publish()
        return true
    }

    /** Removes every script, or every script of [origin]; how many went. */
    @Synchronized
    fun clear(origin: ScriptOrigin? = null): Int {
        val gone = entries.filter { origin == null || it.origin == origin }
        gone.forEach { it.release() }
        entries.removeAll(gone.toSet())
        if (gone.isNotEmpty()) publish()
        return gone.size
    }

    /** Rebuilds the chain and the id map from the list; called with the lock held after any change. */
    private fun publish() {
        val running = entries.filter { it.enabled && it.compiled != null && it.unavailable == null }
        chain = if (running.isEmpty()) null else ScriptChain(running.toList())
        byId = entries.associateBy { it.id }
    }

    /**
     * Process start (FR-004): re-activates the persisted scripts, in their order, before any traffic.
     * A script that cannot apply — no hooks, or it no longer compiles — stays listed with the reason (FR-023).
     */
    @Synchronized
    fun restore(stored: List<StoredScript>, hooksUnavailable: String?) {
        for (s in stored) {
            val entry = ScriptEntry(s.id, s.name, s.origin, s.source, s.installedAtMs)
            entry.enabled = s.enabled
            entry.persisted = true
            if (hooksUnavailable != null) {
                entry.unavailable = io.yamsergey.dta.sidekick.capability.Reasons.scriptHooksOff(hooksUnavailable)
            } else {
                try {
                    compile(entry)
                    if (!s.enabled) entry.release()
                } catch (e: ScriptCompileException) {
                    entry.unavailable = io.yamsergey.dta.sidekick.capability.Reasons.scriptDoesNotCompile(e.message)
                }
            }
            entries.removeAll { it.id == entry.id }
            entries += entry
        }
        publish()
    }

    /**
     * Device log lines for every app start, one per enabled script (constitution v1.4.0, FR-019); a script that
     * cannot apply says so instead.
     */
    fun startLines(): List<String> = synchronized(this) {
        entries.filter { it.enabled }.map {
            val reason = it.unavailable
            if (reason == null) {
                "network script ${it.id} \"${it.name}\" (${originName(it.origin)}) active since ${io.yamsergey.dta.sidekick.util.IsoTime.format(it.installedAtMs)}; it changes this app's network traffic; remove it with network_script_remove"
            } else {
                "network script ${it.id} \"${it.name}\" (${originName(it.origin)}) is installed but NOT applied: $reason"
            }
        }
    }

    private fun originName(origin: ScriptOrigin) = if (origin == ScriptOrigin.RULE) "rule" else "user"

    /** The capability's `script`: how many scripts are listed, which run, and which cannot apply. */
    @Synchronized
    fun summary(): ScriptSummary? {
        if (entries.isEmpty()) return null
        return ScriptSummary(
            count = entries.size,
            enabled = entries.count { it.enabled },
            ids = entries.filter { it.enabled && it.unavailable == null }.map { it.id },
            unavailable = entries.filter { it.enabled && it.unavailable != null }.map { io.yamsergey.dta.sidekick.capability.Reasons.scriptNotApplied(it.id, it.unavailable!!) },
        )
    }

    @Synchronized
    fun markPersisted(id: String, persisted: Boolean) {
        entries.firstOrNull { it.id == id }?.persisted = persisted
    }

    @Synchronized
    fun markAllPersisted(persisted: Boolean) {
        entries.forEach { it.persisted = persisted }
    }

    /** Network degradation codes that apply because of the scripts (contract §5). */
    @Synchronized
    fun degradations(): List<String> = buildList {
        if (entries.any { it.enabled && it.unavailable != null }) add(io.yamsergey.dta.protocol.layout.DegradationCodes.NETWORK_SCRIPT_UNAVAILABLE)
        if (entries.any { it.enabled && it.unavailable == null && !it.persisted }) add(io.yamsergey.dta.protocol.layout.DegradationCodes.NETWORK_SCRIPT_NOT_PERSISTED)
    }

    /** Counts one chain call per script that ran; errors go to the log with the entry they concern. */
    fun account(handler: ScriptHandler, result: ScriptResult<*>, entryId: String?) {
        var moved = false
        for (part in result.parts) {
            val entry = byId[part.script.id] ?: continue
            val r = part.result
            entry.invocations.incrementAndGet()
            if (r.error != null) {
                entry.errors.incrementAndGet()
                moved = true
                log(ScriptLogLevel.ERROR, handler, entryId, r.error, entry.id)
            } else if (r.effect != Effect.None || r.delayMs > 0 || r.throttleBytesPerSecond != null || r.closes.isNotEmpty()) {
                entry.changes.incrementAndGet()
                moved = true
                if (spentByOneHit(entry.origin, entry.source)) onSpent?.invoke(entry.id)
            } else if (r.description != null) {
                // Nothing on the entry to carry it: the words go to the log, with the entry they concern.
                log(ScriptLogLevel.LOG, handler, entryId, "${r.description} (nothing changed)", entry.id)
            }
        }
        if (moved) onCounters?.invoke()
    }

    fun log(level: ScriptLogLevel, handler: ScriptHandler?, entryId: String?, message: String, scriptId: String? = null) {
        synchronized(lines) {
            lines.addLast(ScriptLogLine(nextSeq++, clock(), level, handler, entryId, message, scriptId))
            while (lines.size > logCapacity) lines.removeFirst()
        }
    }

    /** Lines with `seq >= since` (of one script when [id] is given); [ScriptLogPage.skipped] counts those the ring already dropped. */
    fun logs(since: Long, id: String? = null): ScriptLogPage = synchronized(lines) {
        val first = lines.firstOrNull()?.seq ?: nextSeq
        ScriptLogPage(
            lines = lines.filter { it.seq >= since && (id == null || it.scriptId == id) },
            next = nextSeq,
            skipped = (first - since).coerceAtLeast(0),
        )
    }

    /** The list in run order. */
    @Synchronized
    fun list(): ScriptList = ScriptList(entries.map { it.info(withSource = false) }, entries.map { it.id })

    /** One script with its source; null for an unknown id. */
    @Synchronized
    fun info(id: String, withSource: Boolean = true): ScriptInfo? = entries.firstOrNull { it.id == id }?.info(withSource)

    /** Ids in run order (for the store's index). */
    @Synchronized
    fun order(): List<String> = entries.map { it.id }

    @Synchronized
    fun stored(id: String): StoredScript? = entries.firstOrNull { it.id == id }?.let { StoredScript(it.id, it.name, it.origin, it.enabled, it.source, it.installedAtMs) }

    private fun newId(): String {
        while (true) {
            val id = ByteArray(6).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
            if (entries.none { it.id == id }) return id
        }
    }

    private fun ScriptEntry.release() {
        compiled?.close()
        compiled = null
    }

    companion object {
        /**
         * A rule made for the next request (its `// dta-rule` header says so) is done with its first hit: the app turns it off,
         * so every client reads it as off and it does not act again after a restart. A paused stream is not: its window starts
         * with its first hit.
         */
        internal fun spentByOneHit(origin: ScriptOrigin, source: String): Boolean {
            val header = source.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
            return origin == ScriptOrigin.RULE && header.startsWith("// dta-rule ") &&
                "\"duration\":\"nextRequest\"" in header && "\"kind\":\"pauseStream\"" !in header
        }
    }
}
