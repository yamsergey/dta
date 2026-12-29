package io.yamsergey.dta.sidecar.ui.rules

import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.sidecar.link.ScriptsApi

/** Canned scripts for the rules models: what the sidekick would say, no socket. */
class FakeScriptsApi(override var recorded: Boolean = false) : ScriptsApi {
    val scripts = LinkedHashMap<String, ScriptInfo>()
    val sources = HashMap<String, String>()
    val calls = mutableListOf<String>()
    override var paused = false
    override var silent = false
    var listener: ((List<ScriptInfo>) -> Unit)? = null
    var failure: Exception? = null
    /** What the app says its scripts cannot reach; it names it on an enabled one, as the sidekick does. */
    var notReached: List<String> = emptyList()
    private fun said(info: ScriptInfo) = if (info.enabled) info.copy(notApplied = notReached) else info
    private var next = 1

    fun put(info: ScriptInfo, source: String) {
        scripts[info.id] = info
        sources[info.id] = source
    }

    override fun list(): List<ScriptInfo> {
        failure?.let { throw it }
        return scripts.values.map(::said)
    }

    override fun source(id: String): String? = sources[id]

    override fun set(name: String, source: String, origin: ScriptOrigin): ScriptInfo {
        calls += "set $name"
        failure?.let { throw it }
        val info = ScriptInfo(id = "id${next++}", name = name, origin = origin, enabled = true, persisted = true)
        put(info, source)
        changed()
        return said(info)
    }

    override fun enable(id: String, on: Boolean): ScriptInfo {
        calls += "enable $id $on"
        failure?.let { throw it }
        val info = scripts.getValue(id).copy(enabled = on)
        scripts[id] = info
        changed()
        return info
    }

    override fun remove(id: String) {
        calls += "remove $id"
        scripts.remove(id)
        changed()
    }

    override fun onChanged(listener: (List<ScriptInfo>) -> Unit): AutoCloseable? {
        if (recorded) return null
        this.listener = listener
        return AutoCloseable { if (this.listener === listener) this.listener = null }
    }

    /** Counts a hit the way the sidekick does: the script's counter goes up. */
    fun hit(id: String) {
        scripts[id] = scripts.getValue(id).let { it.copy(changes = it.changes + 1, invocations = it.invocations + 1) }
        changed()
    }

    private fun changed() { listener?.invoke(scripts.values.map(::said)) }
}
