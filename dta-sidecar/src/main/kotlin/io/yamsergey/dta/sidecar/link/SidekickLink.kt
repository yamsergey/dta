package io.yamsergey.dta.sidecar.link

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Looper
import io.yamsergey.dta.protocol.rpc.ErrorCodes
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.HelloResult
import io.yamsergey.dta.protocol.rpc.RpcClient
import io.yamsergey.dta.protocol.rpc.RpcConnectionLostException
import io.yamsergey.dta.protocol.rpc.RpcErrorException
import io.yamsergey.dta.protocol.rpc.RpcReply
import io.yamsergey.dta.protocol.rpc.RpcTimeoutException
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Where the link stands (data-model "Link state"). [INCOMPATIBLE]: the app runs a sidekick of another protocol version. */
enum class LinkState { CONNECTING, RUNNING, PAUSED, NOT_RUNNING, INCOMPATIBLE }

/** The state with what to say about it: [reason] when it is not running, [hello] when it is. */
data class LinkStatus(
    val state: LinkState, val reason: String? = null, val hello: HelloResult? = null,
    /** Paused, and not by Android: the process is there and nothing froze it, but it gave no answer (D-404). */
    val silent: Boolean = false,
)

/** The app is running (it answers hello) but did not answer a call in time: it may be reading its history after a start. */
class AppBusyException(message: String) : Exception(message)

/** A call needs a running app and there is none; says where the link stands. */
class NotRunningException(val status: LinkStatus) : Exception(
    if (status.silent) "the app did not answer${status.reason?.let { " ($it)" } ?: ""}; it may be stalled or suspended"
    else "the app is not running: ${status.state.name.lowercase()}${status.reason?.let { " ($it)" } ?: ""}",
)

/** An open connection to the sidekick's socket. */
class LinkSocket(val input: InputStream, val output: OutputStream, val close: () -> Unit)

/** Opens the sidekick's socket; throws [IOException] when it cannot. */
fun interface SocketOpener {
    fun open(): LinkSocket
}

/** The sidekick's abstract local socket, `dta_sidekick_<package>`: the same one the daemon reaches through adb forward. */
class LocalSocketOpener(private val packageName: String) : SocketOpener {
    override fun open(): LinkSocket {
        val socket = LocalSocket()
        try {
            socket.connect(LocalSocketAddress("dta_sidekick_$packageName", LocalSocketAddress.Namespace.ABSTRACT))
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        }
        return LinkSocket(socket.inputStream, socket.outputStream) { runCatching { socket.close() } }
    }
}

fun interface Cancellable {
    fun cancel()
}

/** Runs a task later; a fake clock stands in for it in tests. */
interface Scheduler {
    fun schedule(delayMs: Long, task: () -> Unit): Cancellable
}

/**
 * The sidecar's one connection to the sidekick (feature 081): the same socket and protocol as the daemon's, as one
 * more client (`hello` names it `dta-sidecar`). States: `connecting`, then `running` (hello answered), `paused` (the
 * app's main process is there and says nothing within [helloTimeoutMs]: Android froze it), `notRunning` (no main
 * process: nothing is opened) or `incompatible` (hello refused: another protocol version). A process the system shows
 * as frozen is `paused` at once, without waiting for silence. It looks again every [retryMs] only while a screen is
 * shown ([screenShown], [screenHidden]) and never holds or wakes the app: it opens a socket and nothing else. When the app is not running or paused, [recordedRun] stands in with what the app recorded.
 *
 * @param execute runs a connection attempt (they block up to [helloTimeoutMs]) off the caller's thread.
 */
class SidekickLink(
    private val packageName: String,
    private val processes: ProcessList,
    private val opener: SocketOpener,
    private val recorded: () -> RecordedRun?,
    private val scheduler: Scheduler,
    private val execute: (() -> Unit) -> Unit,
    private val clientVersion: String,
    private val helloTimeoutMs: Long = HELLO_TIMEOUT_MS,
    private val retryMs: Long = RETRY_MS,
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
    /** Milliseconds that only go forward. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onStatus: (LinkStatus) -> Unit = {},
    private val onEvent: (Event) -> Unit = {},
    /** The app answered a hello, a probe or a call. */
    private val onAnswer: () -> Unit = {},
    /** Whether the caller is the main thread: a call there would freeze the screen, so it is refused (found as an ANR on the device). */
    private val onMainThread: () -> Boolean = { Looper.getMainLooper()?.let { it === Looper.myLooper() } == true },
) : Closeable {

    @Volatile var status: LinkStatus = LinkStatus(LinkState.CONNECTING)
        private set

    private val attempt = Any()
    private val state = Any()
    private var client: RpcClient? = null
    private var socket: LinkSocket? = null
    private var shown = false
    private var retry: Cancellable? = null
    private var closed = false
    private var generation = 0
    /** The connection the link cut itself, for silence: the reads still in flight on it end with it. */
    private var cut: RpcClient? = null
    /** A screen was just shown: the open connection is asked now, whenever it last answered. */
    @Volatile private var askNow = false
    /** When the running app last answered a hello or a probe. */
    @Volatile private var answeredAt = 0L
    /** The one dial still waiting for its hello; see [Dial]. */
    @Volatile private var waiting: Dial? = null

    /**
     * A dial and its hello. An app that does not answer keeps every connection ever made to it in its socket's backlog,
     * closed ones too, and a full backlog blocks the next connect: of this process, and of adbd, which takes all of adb
     * with it (about four minutes of one dial every 5 s). So a silent app is dialled once and that dial is waited for.
     */
    private inner class Dial(val socket: LinkSocket) {
        val hello = CompletableFuture<RpcClient>()
        /** Which of the link's connections it is, once taken. */
        @Volatile var generation = -1
        /** No hello within the timeout: it is waited for without blocking anyone. */
        @Volatile var overdue = false

        fun start(): Dial {
            Thread({
                try {
                    hello.complete(
                        RpcClient.start(
                            socket.input, socket.output, CLIENT_NAME, clientVersion,
                            helloTimeoutMs = HELD_HELLO_MS,
                            onEvent = onEvent,
                            onLost = { reason -> lost(generation, reason) },
                        ),
                    )
                } catch (e: Throwable) {
                    hello.completeExceptionally(e)
                }
                if (overdue) execute { connect() }
            }, "dta-sidecar-hello").apply { isDaemon = true }.start()
            return this
        }

        /** The client once it answered; null when it has not yet. Throws what the dial failed with. */
        fun await(ms: Long): RpcClient? = try {
            hello.get(ms, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            overdue = true
            // Answered between the two: the thread may not have seen that nobody waits.
            if (hello.isDone) hello.get() else null
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }

        fun silence(): String = "No WebSocket upgrade within $helloTimeoutMs ms"

        fun discard() {
            if (hello.isDone) runCatching { hello.getNow(null)?.close() }
            runCatching { socket.close() }
        }
    }

    private fun discardWaiting() {
        waiting?.discard()
        waiting = null
    }

    /** A screen of the sidecar is in front: connect now, and keep trying while the app is not answering. */
    fun screenShown() {
        synchronized(state) {
            if (closed) return
            shown = true
            askNow = true
        }
        execute { connect() }
    }

    /** No screen is in front: the retries stop. An open connection stays until the process ends or [close]. */
    fun screenHidden() {
        synchronized(state) {
            shown = false
            retry?.cancel()
            retry = null
        }
    }

    /** One attempt, blocking up to the hello timeout; keeps a connection that is open. */
    fun connect() {
        synchronized(attempt) { connectOnce() }
    }

    private fun connectOnce() {
        if (synchronized(state) { closed }) return
        val connected = status.state == LinkState.RUNNING && client?.isOpen == true
        val frozen = processes.frozen(packageName)
        if (connected && !frozen) {
            probe()
            afterAttempt()
            return
        }
        if (frozen) {
            // Known from the process itself: no waiting for a hello or a call to time out, and nothing is sent to it.
            drop(synchronized(state) { client })
            publish(LinkStatus(LinkState.PAUSED, "$packageName is frozen by Android"))
            afterAttempt()
            return
        }
        // The first attempt says connecting; a retry of a paused or stopped app keeps what it said (no flicker every 5 s).
        if (status.state == LinkState.CONNECTING || status.state == LinkState.INCOMPATIBLE) publish(LinkStatus(LinkState.CONNECTING))
        if (packageName !in processes.running()) {
            discardWaiting()
            publish(LinkStatus(LinkState.NOT_RUNNING, "$packageName is not running"))
            afterAttempt()
            return
        }
        // A dial that failed meanwhile (the process it waited for is gone) says nothing about this one.
        if (waiting?.hello?.isCompletedExceptionally == true) discardWaiting()
        var dial = waiting
        try {
            if (dial == null) dial = Dial(opener.open()).start()
            val c = dial.await(if (dial.overdue) 0 else helloTimeoutMs)
            if (c == null) {
                waiting = dial
                publish(unanswered(dial.silence()))
            } else {
                waiting = null
                synchronized(state) { dial.generation = ++generation; client = c; socket = dial.socket }
                answeredAt = now()
                askNow = false
                publish(LinkStatus(LinkState.RUNNING, hello = c.hello))
                onAnswer()
                // Lost between the hello and its adoption: nothing else would say so.
                if (!c.isOpen) lost(dial.generation, "closed")
            }
        } catch (e: RpcErrorException) {
            waiting = null
            dial?.discard()
            if (e.code == ErrorCodes.VERSION_INCOMPATIBLE) publish(LinkStatus(LinkState.INCOMPATIBLE, e.message))
            else publish(unanswered(e.message ?: "hello refused"))
        } catch (e: Throwable) {
            waiting = null
            dial?.discard()
            publish(unanswered(e.message ?: e.javaClass.simpleName))
        }
        afterAttempt()
    }

    /**
     * D-413: an idle screen asks the app nothing, so a stall would be said only after a tap. Every [PROBE_MS] the open
     * connection is asked for anything at all (an app that does not know the method still answers). Silence is checked
     * with a fresh hello before anything is cut: the connection's reader may only be busy with a long call.
     */
    private fun probe() {
        if (!synchronized(state) { shown } || (!askNow && now() - answeredAt < PROBE_MS)) return
        val c = synchronized(state) { client } ?: return
        askNow = false
        try {
            c.call(PROBE_METHOD, timeoutMs = probeTimeoutMs)
            onAnswer()
        } catch (_: RpcTimeoutException) {
            checkOnAFreshDial(c)
        } catch (_: RpcErrorException) {
            // An answer, if an error: it is there.
            onAnswer()
        } catch (_: Exception) {
            // A lost link says so itself.
        }
        answeredAt = now()
    }

    /** A dial of its own: answered, [quiet] is only busy and is kept; silent, [quiet] is cut and that dial is waited for. */
    private fun checkOnAFreshDial(quiet: RpcClient) {
        var dial: Dial? = null
        try {
            dial = Dial(opener.open()).start()
            if (dial.await(helloTimeoutMs) != null) {
                onAnswer()
                return dial.discard()
            }
            drop(quiet)
            waiting = dial
            publish(unanswered(dial.silence()))
        } catch (e: Throwable) {
            dial?.discard()
            drop(quiet)
            publish(unanswered(e.message ?: e.javaClass.simpleName))
        }
    }

    /** Nothing answered: paused, unless the process is gone by now; silent unless Android froze it meanwhile. */
    private fun unanswered(reason: String): LinkStatus =
        if (processes.frozen(packageName)) LinkStatus(LinkState.PAUSED, "$packageName is frozen by Android")
        else if (packageName in processes.running()) LinkStatus(LinkState.PAUSED, reason, silent = true)
        else LinkStatus(LinkState.NOT_RUNNING, "$packageName is not running")

    /**
     * Calls the sidekick; [NotRunningException] when the link is not running. A call that gets no answer in time means
     * Android froze the app after the connection was made: the link becomes `paused`, its connection is closed, the
     * recorded run stands in and the retries go on while a screen is shown.
     */
    fun call(method: String, params: JsonObject? = null, timeoutMs: Long = 10_000): RpcReply {
        check(!onMainThread()) { "call($method) on the main thread: calls to the app run on the session's worker" }
        if (processes.frozen(packageName)) connect() // drops the connection and says paused: nothing is waited for
        val c = synchronized(state) { client }?.takeIf { it.isOpen } ?: throw NotRunningException(status)
        try {
            return c.call(method, params, timeoutMs).also { onAnswer() }
        } catch (e: RpcTimeoutException) {
            afterTimeout(c, e.message ?: "no answer in time")
        } catch (e: RpcConnectionLostException) {
            // D-415: cut by the link because the app went silent. "Closed by this side" is not what happened to the read.
            if (synchronized(state) { cut !== c }) throw e
            answerFor("the connection was cut as silent")
        }
    }

    /**
     * No answer in time: the connection is dropped and a new one asked to say hello. No hello: Android froze the app
     * after the connection was made, the link is paused and the recorded run stands in. A hello: the app is alive and
     * only slow (reading its history after a start), so the link stays running and the caller may ask again.
     */
    private fun afterTimeout(timedOut: RpcClient, reason: String): Nothing {
        drop(timedOut)
        answerFor(reason)
    }

    /** What a read the app gave no answer to ends with: a look at the app now (after whatever look is running) says which. */
    private fun answerFor(reason: String): Nothing {
        connect()
        if (status.state == LinkState.RUNNING) throw AppBusyException("$packageName is still running but did not answer in time ($reason); it may be reading its history after a start")
        throw NotRunningException(status)
    }

    /** Closes [dropped] and its socket, if it is still the link's connection; what it says afterwards is not listened to. */
    private fun drop(dropped: RpcClient?) {
        if (dropped == null) return
        val s: LinkSocket?
        synchronized(state) {
            if (client === dropped && !closed) {
                client = null
                cut = dropped
                s = socket
                socket = null
                generation++
            } else s = null
        }
        runCatching { dropped.close() }
        runCatching { s?.close?.invoke() }
    }

    /** The recorded run while the app is not running or paused; null while it answers or before it is known. */
    fun recordedRun(): RecordedRun? = when (status.state) {
        LinkState.NOT_RUNNING, LinkState.PAUSED -> recorded()
        else -> null
    }

    override fun close() {
        val c: RpcClient?
        val s: LinkSocket?
        synchronized(state) {
            closed = true
            retry?.cancel(); retry = null
            c = client; s = socket
            client = null; socket = null
        }
        runCatching { c?.close() }
        runCatching { s?.close?.invoke() }
        discardWaiting()
    }

    private fun lost(mine: Int, reason: String) {
        synchronized(state) {
            if (mine != generation || closed) return
            client = null
        }
        runCatching { socket?.close?.invoke() }
        // A frozen process keeps its socket: a connection that ended is a process that is going, or one that dropped it.
        when {
            packageName !in processes.running() -> publish(LinkStatus(LinkState.NOT_RUNNING, "$packageName stopped ($reason)"))
            processes.frozen(packageName) -> publish(LinkStatus(LinkState.PAUSED, reason))
            else -> {
                publish(LinkStatus(LinkState.CONNECTING, reason))
                afterAttempt(LOST_LOOK_MS)
                return
            }
        }
        afterAttempt()
    }

    private fun publish(next: LinkStatus) {
        status = next
        onStatus(next)
    }

    /** The next look is queued only while a screen is shown: a retry, or for a running app whether it is frozen now. */
    private fun afterAttempt(soon: Long? = null) {
        synchronized(state) {
            retry?.cancel()
            retry = null
            if (!shown || closed) return
            // A running app is only looked at (no socket): often enough to say "paused" about when it is.
            val delay = soon ?: if (status.state == LinkState.RUNNING) WATCH_MS else retryMs
            retry = scheduler.schedule(delay) { execute { connect() } }
        }
    }

    companion object {
        const val CLIENT_NAME = "dta-sidecar"
        const val HELLO_TIMEOUT_MS = 1_500L
        const val RETRY_MS = 5_000L
        const val WATCH_MS = 1_000L
        const val LOST_LOOK_MS = 500L
        /** How often a running app is asked whether it still answers, and how long it has. */
        const val PROBE_MS = 10_000L
        const val PROBE_TIMEOUT_MS = 5_000L
        private const val PROBE_METHOD = "ping"
        /** How long a dial's hello is waited for at all: a breakpoint lasts as long as its owner reads. */
        const val HELD_HELLO_MS = 24 * 60 * 60_000L

        /** The link of the running app's sidecar: its own socket, its own process list, the recorded run under the app's files. */
        fun create(context: Context, clientVersion: String, onStatus: (LinkStatus) -> Unit = {}, onEvent: (Event) -> Unit = {}, onAnswer: () -> Unit = {}): SidekickLink {
            val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "dta-sidecar-link").apply { isDaemon = true } }
            val scheduler = object : Scheduler {
                override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
                    val future = worker.schedule(task, delayMs, TimeUnit.MILLISECONDS)
                    return Cancellable { future.cancel(false) }
                }
            }
            val root = File(context.noBackupFilesDir, "dta/network")
            return SidekickLink(
                packageName = context.packageName,
                processes = AppProcesses(context),
                opener = LocalSocketOpener(context.packageName),
                recorded = { RecordedRun.open(root) },
                scheduler = scheduler,
                execute = { worker.execute(it) },
                clientVersion = clientVersion,
                onStatus = onStatus,
                onEvent = onEvent,
                onAnswer = onAnswer,
            )
        }
    }
}
