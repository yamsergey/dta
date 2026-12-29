package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.ScriptEvents
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptList
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.ScriptRemoveResult
import io.yamsergey.dta.protocol.network.ScriptsChanged
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.RpcReply
import io.yamsergey.dta.sidekick.network.script.StoredScript
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The network scripts the rules screen uses (feature 081, US3): the running app's list asked through the link, or the
 * stored list read from its files when it is not running (then [recorded] is true and no change is possible).
 */
interface ScriptsApi {
    /** The answers come from the app's files: it is not running. */
    val recorded: Boolean

    /** The app is there and Android paused it: why the answers come from its files. */
    val paused: Boolean get() = false
    /** Paused, and not by Android: the process is there and did not answer (D-404). */
    val silent: Boolean get() = false

    /** The scripts in the order they run. */
    fun list(): List<ScriptInfo>

    /** The source of one script; null when there is none. */
    fun source(id: String): String?

    fun set(name: String, source: String, origin: ScriptOrigin): ScriptInfo

    fun enable(id: String, on: Boolean): ScriptInfo

    fun remove(id: String)

    /** Calls [listener] with the whole list after every change (`network.script.changed`); null when the app cannot push. Close it to stop. */
    fun onChanged(listener: (List<ScriptInfo>) -> Unit): AutoCloseable?
}

/** The running app, asked through the link: `network_script_list`, `_status`, `_set`, `_enable`, `_remove`, and the pushed change. */
class LinkScriptsApi(
    private val call: (method: String, params: JsonObject?, timeoutMs: Long) -> RpcReply,
    private val events: EventHub,
) : ScriptsApi {
    override val recorded: Boolean get() = false

    override fun list(): List<ScriptInfo> =
        DtaJson.decodeFromJsonElement(ScriptList.serializer(), call("network_script_list", null, CALL_MS).result).scripts

    override fun source(id: String): String? =
        DtaJson.decodeFromJsonElement(ScriptInfo.serializer(), call("network_script_status", buildJsonObject { put("id", id) }, CALL_MS).result).source

    override fun set(name: String, source: String, origin: ScriptOrigin): ScriptInfo =
        DtaJson.decodeFromJsonElement(ScriptInfo.serializer(), call("network_script_set", buildJsonObject {
            put("name", name); put("source", source); put("origin", if (origin == ScriptOrigin.RULE) "rule" else "user")
        }, CALL_MS).result)

    override fun enable(id: String, on: Boolean): ScriptInfo =
        DtaJson.decodeFromJsonElement(ScriptInfo.serializer(), call("network_script_enable", buildJsonObject { put("id", id); put("on", on) }, CALL_MS).result)

    override fun remove(id: String) {
        DtaJson.decodeFromJsonElement(ScriptRemoveResult.serializer(), call("network_script_remove", buildJsonObject { put("id", id) }, CALL_MS).result)
    }

    override fun onChanged(listener: (List<ScriptInfo>) -> Unit): AutoCloseable? = events.add { event ->
        if (event.name == ScriptEvents.CHANGED) {
            event.data?.let { runCatching { DtaJson.decodeFromJsonElement(ScriptsChanged.serializer(), it) }.getOrNull() }?.let { listener(it.scripts) }
        }
    }

    private companion object {
        const val CALL_MS = 15_000L
    }
}

/**
 * The app's stored scripts, read-only: nothing is written and the app is not woken. Their hits are counted from the recorded
 * requests and messages of the latest run (the counters themselves live in the app's process); errors and runs are not known (0).
 */
class RecordedScriptsApi(
    private val stored: () -> List<StoredScript>,
    /** The recorded entries, taken one at a time and not kept (D-409). */
    private val entries: () -> Sequence<NetworkEntry> = { emptySequence() },
    /** The latest run; it may have recorded nothing. Null: the run of the last entry. */
    private val currentRun: () -> String? = { null },
) : ScriptsApi {
    override val recorded: Boolean get() = true

    override fun list(): List<ScriptInfo> {
        val scripts = stored()
        if (scripts.isEmpty()) return emptyList()
        val run = currentRun() ?: entries().lastOrNull()?.runId.orEmpty()
        // As the app counts them: one for each handler that changed something.
        val counts = HashMap<String, Long>()
        val since = scripts.associate { it.id to it.installedAtMs }
        for (entry in entries()) {
            if (entry.runId != run) continue
            for (i in entry.interventions) {
                val installed = since[i.scriptId] ?: continue
                if (i.error == null && entry.timeMs >= installed) counts[i.scriptId] = (counts[i.scriptId] ?: 0L) + i.handlers.size
            }
        }
        return scripts.map { s ->
            val hits = counts[s.id] ?: 0L
            ScriptInfo(id = s.id, name = s.name, origin = s.origin, enabled = s.enabled, installedAtMs = s.installedAtMs, persisted = true, changes = hits)
        }
    }

    override fun source(id: String): String? = stored().firstOrNull { it.id == id }?.source

    private fun refuse(): Nothing = throw IllegalStateException("the app isn't running")

    override fun set(name: String, source: String, origin: ScriptOrigin): ScriptInfo = refuse()
    override fun enable(id: String, on: Boolean): ScriptInfo = refuse()
    override fun remove(id: String) = refuse()
    override fun onChanged(listener: (List<ScriptInfo>) -> Unit): AutoCloseable? = null
}
