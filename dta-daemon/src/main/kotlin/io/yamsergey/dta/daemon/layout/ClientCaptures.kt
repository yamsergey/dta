package io.yamsergey.dta.daemon.layout

import io.yamsergey.dta.daemon.server.ClientKey
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.ops.ClientKind
import java.util.concurrent.ConcurrentHashMap

/**
 * 077 R1: the last whole capture of each app per client, in memory. An agent's ids are opened against its own capture, so
 * the plugin's Auto refresh (another key) never moves them. A client's capture is replaced by that client's next whole
 * capture, and dropped when its connection closes (not the shared CLI key, which outlives each command), when its MCP
 * session ends, and when the app process ends. [SelectionStore.latest] stays for 055's selection.
 */
class ClientCaptures {
    class Taken(val capture: LayoutCapture, val takenAt: Long)

    private data class App(val serial: String, val pkg: String)

    private val known = ConcurrentHashMap.newKeySet<ClientKey>()
    private val captures = ConcurrentHashMap<ClientKey, ConcurrentHashMap<App, Taken>>()

    /** [key] made a request; it is known until it is dropped. */
    fun note(key: ClientKey) {
        known.add(key)
    }

    fun keys(): Set<ClientKey> = known.toSet()

    fun put(key: ClientKey, serial: String, pkg: String, capture: LayoutCapture, at: Long) {
        known.add(key)
        captures.getOrPut(key) { ConcurrentHashMap() }[App(serial, pkg)] = Taken(capture, at)
    }

    fun get(key: ClientKey, serial: String, pkg: String): Taken? = captures[key]?.get(App(serial, pkg))

    /** A connection closed: its keys go. The shared CLI key stays. */
    fun dropConnection(connection: String) {
        known.filter { it.connection == connection && it.kind != ClientKind.CLI }.forEach(::drop)
    }

    /** An MCP session ended (its DELETE). */
    fun dropAgentSession(connection: String, session: String) {
        known.filter { it.connection == connection && it.agentSession == session }.forEach(::drop)
    }

    /** The app's process ended: no client's capture of it is of anything now. */
    fun ended(serial: String, pkg: String) {
        captures.values.forEach { it.remove(App(serial, pkg)) }
    }

    private fun drop(key: ClientKey) {
        known.remove(key)
        captures.remove(key)
    }
}
