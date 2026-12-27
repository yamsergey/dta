package io.yamsergey.dta.sidekick.network.okhttp

import okhttp3.Call
import java.util.Collections
import java.util.WeakHashMap

/**
 * Per-call link between the app-level [ScriptInterceptor] and the network-level
 * [DtaInterceptor]: the entry ids the network layer created for a call (one per attempt:
 * redirects, retries). Calls are held weakly.
 */
internal class CallContexts {
    private val entries: MutableMap<Call, MutableList<String>> = Collections.synchronizedMap(WeakHashMap())

    private val holds: MutableMap<Call, Long> = Collections.synchronizedMap(WeakHashMap())

    /** A script held [call] this long before it went on; the first entry made for it counts the wait. */
    fun held(call: Call, ms: Long) {
        holds[call] = ms
    }

    fun takeHeld(call: Call): Long = holds.remove(call) ?: 0

    private val unanswered: MutableMap<Call, MutableSet<String>> = Collections.synchronizedMap(WeakHashMap())

    /** The attempt [entryId] got no response: what it [waited] for a script is part of the wait for the next attempt's answer too. */
    fun unanswered(call: Call, entryId: String, waited: Long) {
        synchronized(unanswered) { unanswered.getOrPut(call) { mutableSetOf() } += entryId }
        if (waited > 0) held(call, waited)
    }

    /** The first of [call]'s attempts that got a response, as an index into [entries]; the last one when none did. */
    fun answering(call: Call): Int {
        val ids = entries(call)
        val failed = synchronized(unanswered) { unanswered[call]?.toSet().orEmpty() }
        return ids.indexOfFirst { it !in failed }.takeIf { it >= 0 } ?: ids.lastIndex
    }

    fun entryCreated(call: Call, entryId: String) {
        synchronized(entries) { entries.getOrPut(call) { mutableListOf() } += entryId }
    }

    private val handshakes: MutableMap<Call, HandshakeNote> = Collections.synchronizedMap(WeakHashMap())

    /**
     * What the script did to a WebSocket handshake. OkHttp runs no network interceptor for it, so
     * no HTTP entry carries this: the connection entry takes it (see [WsHandshakeScript]).
     */
    fun handshakeScripted(call: Call, note: HandshakeNote) {
        handshakes[call] = note
    }

    fun handshake(call: Call): HandshakeNote? = handshakes[call]

    /** Entries the network layer recorded for [call]; empty when the request never got there. */
    fun entries(call: Call): List<String> = synchronized(entries) { entries[call]?.toList() ?: emptyList() }
}

/** The script's record on a WebSocket handshake, and the request the app built when the script changed it. */
internal class HandshakeNote(
    val records: List<io.yamsergey.dta.protocol.network.InterventionRecord>,
    /** The handshake as sent (where it connected), when the script changed it. */
    val sentUrl: String?,
    val appRequest: io.yamsergey.dta.protocol.network.HttpRequestSnapshot?,
)
