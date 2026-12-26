package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.ScriptClearResult
import io.yamsergey.dta.protocol.network.ScriptEvents
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptList
import io.yamsergey.dta.protocol.network.ScriptLogPage
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.ScriptRemoveResult
import io.yamsergey.dta.protocol.network.ScriptsChanged
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import io.yamsergey.dta.protocol.rpc.MethodRegistry
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * `network_script_set`, `_list`, `_status`, `_enable`, `_remove`, `_clear`, `_logs` (protocol 4):
 * installing is an explicit client action (constitution v1.4.0); scripts are
 * persisted so they apply from the next process start until removed. After any change to the list the
 * event `network.script.changed` goes to every session.
 *
 * @param notReached libraries in the app the scripts cannot reach, one statement each (named on an enabled script)
 * @param publish the session hub's publish; the list changes go out as [ScriptEvents.CHANGED]
 * @param unavailable why intervention cannot apply right now (hooks not attached), or null
 */
class NetworkScriptMethods(
    private val runtime: ScriptRuntime,
    private val store: ScriptStore,
    private val notReached: () -> List<String> = { emptyList() },
    private val publish: (String, JsonElement?) -> Unit = { _, _ -> },
    /** Runs the coalesced push of hit counts off the app's network threads. */
    private val scheduler: io.yamsergey.dta.sidekick.util.TaskScheduler = io.yamsergey.dta.sidekick.util.ThreadScheduler("dta-script-hits"),
    private val unavailable: () -> String?,
) {
    private val hits = HitPush(scheduler) { changed() }

    init {
        runtime.onCounters = hits::poke
        runtime.onSpent = { id -> scheduler.schedule(0) { turnOffSpent(id) } }
    }

    fun install(registry: MethodRegistry) {
        registry.register("network_script_set") { ctx -> encode(set(ctx.params)) }
        registry.register("network_script_list") { DtaJson.encodeToJsonElement(ScriptList.serializer(), list()) }
        registry.register("network_script_status") { ctx -> encode(status(ctx.params)) }
        registry.register("network_script_enable") { ctx -> encode(enable(ctx.params)) }
        registry.register("network_script_remove") { ctx -> DtaJson.encodeToJsonElement(ScriptRemoveResult.serializer(), remove(ctx.params)) }
        registry.register("network_script_clear") { ctx -> DtaJson.encodeToJsonElement(ScriptClearResult.serializer(), clear(ctx.params)) }
        registry.register("network_script_logs") { ctx -> DtaJson.encodeToJsonElement(ScriptLogPage.serializer(), logs(ctx.params)) }
    }

    private fun encode(info: ScriptInfo) = DtaJson.encodeToJsonElement(ScriptInfo.serializer(), info)

    fun set(params: JsonObject?): ScriptInfo {
        val source = string(params, "source") ?: throw InvalidParamsException("network_script_set requires a string 'source'")
        if (source.length > MAX_SOURCE_CHARS) throw InvalidParamsException("script is ${source.length} characters; the limit is $MAX_SOURCE_CHARS")
        val name = string(params, "name")?.trim()?.takeIf { it.isNotEmpty() } ?: throw InvalidParamsException("network_script_set requires a 'name' (shown in the list)")
        val origin = when (val o = string(params, "origin")) {
            null, "user" -> ScriptOrigin.USER
            "rule" -> ScriptOrigin.RULE
            else -> throw InvalidParamsException("origin: takes user or rule; was '$o'")
        }
        val id = string(params, "id")?.also { if (!ID.matches(it)) throw InvalidParamsException("id: letters, digits, '-' and '_' only, up to 64; was '$it'") }
        val enabled = (params?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true
        unavailable()?.let { throw IllegalStateException(io.yamsergey.dta.sidekick.capability.Reasons.offBecauseHooks("the network script cannot be applied", it)) }
        val info = try {
            runtime.install(source, id = id, name = name, origin = origin, enabled = enabled)
        } catch (e: ScriptCompileException) {
            throw InvalidParamsException("script does not compile: ${e.message}")
        }
        persist(info.id)
        changed()
        return withGaps(runtime.info(info.id, withSource = false)!!)
    }

    fun list(): ScriptList = runtime.list().let { it.copy(scripts = it.scripts.map(::withGaps)) }

    fun status(params: JsonObject?): ScriptInfo {
        val id = id(params)
        return withGaps(runtime.info(id, withSource = true) ?: throw InvalidParamsException("no network script with id '$id' (network_script_list names them)"))
    }

    fun enable(params: JsonObject?): ScriptInfo {
        val id = id(params)
        val on = (params?.get("on") as? JsonPrimitive)?.booleanOrNull ?: throw InvalidParamsException("network_script_enable requires a boolean 'on'")
        if (on) unavailable()?.let { throw IllegalStateException(io.yamsergey.dta.sidekick.capability.Reasons.offBecauseHooks("the network script cannot be applied", it)) }
        val info = try {
            runtime.setEnabled(id, on)
        } catch (e: ScriptCompileException) {
            throw InvalidParamsException("script does not compile: ${e.message}")
        } ?: throw InvalidParamsException("no network script with id '$id' (network_script_list names them)")
        persist(id)
        changed()
        return withGaps(info)
    }

    /** A spent next-request rule is turned off like any other: stored, and said to every session. */
    private fun turnOffSpent(id: String) {
        runtime.setEnabled(id, false) ?: return
        persist(id)
        changed()
    }

    fun remove(params: JsonObject?): ScriptRemoveResult {
        val id = id(params)
        val removed = runtime.remove(id)
        if (removed) {
            store.remove(id)
            store.saveOrder(runtime.order())
            changed()
        }
        return ScriptRemoveResult(removed)
    }

    fun clear(params: JsonObject?): ScriptClearResult {
        val origin = when (val o = string(params, "origin")) {
            null -> null
            "user" -> ScriptOrigin.USER
            "rule" -> ScriptOrigin.RULE
            else -> throw InvalidParamsException("origin: takes user or rule; was '$o'")
        }
        val before = runtime.order()
        val removed = runtime.clear(origin)
        if (origin == null) store.clear() else (before - runtime.order().toSet()).forEach { store.remove(it) }
        store.saveOrder(runtime.order())
        if (removed > 0) changed()
        return ScriptClearResult(removed)
    }

    fun logs(params: JsonObject?): ScriptLogPage =
        runtime.logs((params?.get("since") as? JsonPrimitive)?.longOrNull ?: 0, string(params, "id"))

    /** Writes one script's files and the run order; says so on the script when it cannot. */
    private fun persist(id: String) {
        val stored = runtime.stored(id) ?: return
        val ok = store.save(stored) && store.saveOrder(runtime.order())
        runtime.markPersisted(id, ok)
    }

    private fun changed() {
        val scripts = runtime.list().scripts.map(::withGaps)
        runCatching { publish(ScriptEvents.CHANGED, DtaJson.encodeToJsonElement(ScriptsChanged.serializer(), ScriptsChanged(scripts))) }
    }

    private fun withGaps(info: ScriptInfo) = if (info.enabled && info.unavailable == null) info.copy(notApplied = notReached()) else info

    private fun string(params: JsonObject?, key: String): String? = (params?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun id(params: JsonObject?): String = string(params, "id") ?: throw InvalidParamsException("requires a string 'id' (network_script_list names them)")

    companion object {
        const val MAX_SOURCE_CHARS = 1_000_000
        private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    }
}

/**
 * Pushes the list again when a script's counters moved, so a rule's hit count follows without polling: one push per
 * [MIN_GAP_MS] at most. The first hit is pushed at once, hits inside the gap by one push when it ends. The push runs on
 * the scheduler's thread, never on the app's network thread that made the hit.
 */
internal class HitPush(private val scheduler: io.yamsergey.dta.sidekick.util.TaskScheduler, private val push: () -> Unit) {
    private var lastPushMs = Long.MIN_VALUE
    private var pending = false

    fun poke() {
        synchronized(this) {
            if (pending) return
            pending = true
            val wait = if (lastPushMs == Long.MIN_VALUE) 0 else (lastPushMs + MIN_GAP_MS - scheduler.nowMs()).coerceAtLeast(0)
            scheduler.schedule(wait) {
                synchronized(this) { pending = false; lastPushMs = scheduler.nowMs() }
                push()
            }
        }
    }

    private companion object {
        const val MIN_GAP_MS = 500L
    }
}
