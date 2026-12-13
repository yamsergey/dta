package io.yamsergey.dta.studio

import io.yamsergey.dta.client.DaemonClient
import io.yamsergey.dta.client.DaemonLauncher
import io.yamsergey.dta.client.DaemonStartException
import io.yamsergey.dta.client.VersionConflictException
import io.yamsergey.dta.protocol.ops.DaemonEvents
import io.yamsergey.dta.protocol.ops.DaemonReplacedEvent
import io.yamsergey.dta.protocol.ops.DaemonStoppingEvent
import io.yamsergey.dta.protocol.ops.VersionIdentity
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * The IDE's one connection to the shared daemon (research R4, FR-015/016). It starts or joins
 * the daemon, follows a replacement by a newer one, and states every other outcome; it never
 * stops the daemon and never restarts one somebody stopped (constitution II).
 */
class DaemonSession(
    private val connect: suspend () -> DaemonLauncher.Connected,
    private val scope: CoroutineScope,
    /** D-065: a connection to the running daemon whatever its version (null when none runs), to follow one this IDE conflicts with. */
    private val conflicting: (suspend () -> DaemonClient?)? = null,
    /** D-222: how often a stopped or lost daemon's home is looked at for another one (never started from here). */
    private val rejoinPollMs: Long = 1_000,
) {
    sealed interface State {
        data object Starting : State
        data class Connected(val client: DaemonClient, val version: String, val statements: List<String>) : State
        data class Replaced(val by: String) : State
        data class Conflict(val message: String) : State
        data class Failed(val message: String, val action: String = "Retry") : State
    }

    private val mutable = MutableStateFlow<State>(State.Starting)
    val state: StateFlow<State> = mutable.asStateFlow()
    private var job: Job? = null

    fun start() = start(note = null)

    private fun start(note: String?) {
        job?.cancel()
        if (note == null) mutable.value = State.Starting
        job = scope.launch { run(note) }
    }

    fun retry() = start()

    /** [note] says why this is a reconnection, so the connected state still tells it. */
    private suspend fun run(note: String?) {
        val connected = try {
            connect()
        } catch (e: VersionConflictException) {
            mutable.value = State.Conflict(e.message!!)
            followConflict()
            return
        } catch (e: DaemonStartException) {
            mutable.value = State.Failed(e.message!!)
            return
        } catch (e: Exception) {
            mutable.value = State.Failed("Could not reach the DTA daemon: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        val client = connected.client
        mutable.value = State.Connected(client, client.daemon.identity.display, listOfNotNull(note) + connected.statements)
        ended(client)
    }

    /**
     * D-065: the conflict lasts only while the newer daemon runs. It is followed as any connection is
     * (without using it), so its end is stated: stopped (Start, never restarted behind the person's
     * back), replaced (connected again), or gone (Retry). Without it the conflict banner would outlive it.
     */
    private suspend fun followConflict() {
        val follow = conflicting ?: return
        val client = runCatching { follow() }.getOrNull()
        if (client == null) {
            mutable.value = State.Failed("Lost the connection to the DTA daemon: it is no longer running.")
            return
        }
        // A retry or dispose ends the follow: the newer daemon keeps no connection of this IDE.
        try {
            ended(client)
        } finally {
            withContext(NonCancellable) { runCatching { client.close() } }
        }
    }

    /** One place decides what the end of a connection means: replaced, stopped, or lost. */
    private suspend fun ended(client: DaemonClient) {
        client.awaitGone()
        val ended = client.endedBy
        when (ended?.name) {
            DaemonEvents.REPLACED -> {
                val by = runCatching { DtaJson.decodeFromJsonElement(DaemonReplacedEvent.serializer(), ended.data!!).by.display }.getOrDefault("a newer version")
                mutable.value = State.Replaced(by)
                val replacer = runCatching { DtaJson.decodeFromJsonElement(DaemonReplacedEvent.serializer(), ended.data!!).by }.getOrNull()
                if (replacer != null) awaitReplacement(replacer)
                start(note = "the DTA daemon was replaced by $by; reconnected")
            }
            DaemonEvents.STOPPING -> {
                val reason = runCatching { DtaJson.decodeFromJsonElement(DaemonStoppingEvent.serializer(), ended.data!!).reason }.getOrDefault("no reason given")
                mutable.value = State.Failed("The DTA daemon stopped: $reason.", action = "Start")
                awaitDaemonAgain()
            }
            else -> {
                mutable.value = State.Failed("Lost the connection to the DTA daemon: ${client.goneReason}.")
                awaitDaemonAgain()
            }
        }
    }

    /**
     * D-222: another client (the plugin's own agent server, a CLI) may start a daemon on this home after
     * ours stopped. Watching for it never starts one (constitution II); once one runs, this IDE takes it up
     * instead of staying on "stopped" until Start.
     */
    private suspend fun awaitDaemonAgain() {
        val follow = conflicting ?: return
        while (true) {
            delay(rejoinPollMs)
            val running = runCatching { follow() }.getOrNull() ?: continue
            withContext(NonCancellable) { runCatching { running.close() } }
            start(note = "the DTA daemon is running again; reconnected")
            return
        }
    }

    /**
     * D-065: the replaced daemon answers for a moment after it said so, and the replacer starts its own
     * daemon only once it is gone. Joining at once would join the dying one ("stopped" with Start); starting
     * one would race the replacer's ("another DTA daemon serves …"). So the reconnect waits, without
     * starting anything, until the daemon running is the one the replacement named, or until
     * [REPLACEMENT_WAIT_MS] (the replacer gave up: this IDE starts its own).
     */
    private suspend fun awaitReplacement(by: VersionIdentity) {
        val follow = conflicting ?: return
        val deadline = System.currentTimeMillis() + REPLACEMENT_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            val running = runCatching { follow() }.getOrNull()
            val found = running?.daemon?.identity == by
            running?.let { withContext(NonCancellable) { runCatching { it.close() } } }
            if (found) return
            delay(100)
        }
    }

    /** Closes this IDE's connection; the daemon keeps running for its other clients. */
    fun dispose() {
        val current = mutable.value
        job?.cancel()
        if (current is State.Connected) runBlocking { runCatching { current.client.close() } }
    }

    private companion object {
        /** The launcher's own wait for a replaced daemon (10 s) plus its start timeout (20 s). */
        const val REPLACEMENT_WAIT_MS = 30_000L
    }
}
