package io.yamsergey.dta.daemon.connection

import io.yamsergey.dta.daemon.adb.AppNotRunningException
import io.yamsergey.dta.daemon.adb.AppWithoutDtaException
import io.yamsergey.dta.daemon.discovery.ConnectionKey
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.HelloResult
import io.yamsergey.dta.protocol.rpc.PROTOCOL_VERSION
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class FakeConnection(packageName: String) : AppConnection {
    override val hello = HelloResult(PROTOCOL_VERSION, "dta-sidekick", "0.1.0", packageName)
    override val events: SharedFlow<Event> = MutableSharedFlow()
    var open = true
    var pingHealthy = true
    var closeCount = 0

    override val isOpen: Boolean get() = open

    override suspend fun request(method: String, params: JsonObject?, timeout: Duration?): JsonElement {
        if (!open) throw ConnectionLostException("app disconnected")
        if (method == "ping" && !pingHealthy) throw ConnectionLostException("app disconnected")
        return JsonPrimitive("ok")
    }

    override suspend fun close() {
        open = false
        closeCount++
    }
}

private class FakeForwards {
    val active = mutableMapOf<ConnectionKey, Int>()
    val removed = mutableListOf<Int>()
    var refuse = false
    /** The process runs but its sidekick does not listen (yet): an app starting, or one built without DTA. */
    var withoutDta = false
    private var nextPort = 40000

    fun forward(key: ConnectionKey): Int {
        if (refuse) throw AppNotRunningException("${key.packageName} is not running on ${key.serial} — launch it first")
        if (withoutDta) throw AppWithoutDtaException("${key.packageName} is running on ${key.serial} without DTA — build it with DTA")
        val port = nextPort++
        active[key] = port
        return port
    }

    fun remove(serial: String, port: Int) {
        removed += port
        active.entries.removeIf { it.value == port }
    }
}

class SidekickConnectionManagerTest {

    private val key = ConnectionKey("emulator-5554", "com.example.fixture")

    private class Harness {
        val forwards = FakeForwards()
        var dialCount = AtomicInteger(0)
        var dialDelay: Duration = Duration.ZERO
        var dialShouldFail = false
        var built = mutableListOf<FakeConnection>()
        /** A stalled app: a dial is answered when this completes, and by nothing else. */
        var stalled: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var now = 0L
        val logged = mutableListOf<String>()

        val manager = SidekickConnectionManager(
            forwardOps = ForwardOps(
                forward = { forwards.forward(it) },
                remove = { serial, port -> forwards.remove(serial, port) },
            ),
            connector = { key, port ->
                dialCount.incrementAndGet()
                if (dialDelay > Duration.ZERO) delay(dialDelay)
                stalled?.await()
                // Each try is on its own forward, so the message names a new port (D-074).
                if (dialShouldFail) throw ConnectException("cannot reach sidekick at ws://127.0.0.1:$port/ (request timed out) — restart the app and retry")
                FakeConnection(key.packageName).also { built += it }
            },
            probe = { connection -> runCatching { connection.request("ping", null, 2.seconds) }.isSuccess },
            cooldown = 2.seconds,
            clock = { now },
            log = { logged += it },
            answerWithin = 500.milliseconds,
        )
    }

    /** What a connect ended with, or null when it was still waiting after two seconds. */
    private suspend fun Harness.tried(): Result<AppConnection>? = kotlinx.coroutines.withTimeoutOrNull(2.seconds) { runCatching { manager.connect(key) } }

    /**
     * D-414: a stalled app takes nothing from its socket's backlog, and closing a connection does not free its place.
     * Every dial through adbd stayed in it; when it was full adbd blocked, and adb stopped answering for the device.
     */
    @Test
    fun `a stalled app has one dial in flight, waited for again and taken when it answers`() = runBlocking<Unit> {
        val h = Harness()
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        h.stalled = answer
        repeat(6) {
            val e = h.tried()?.exceptionOrNull()
            assertTrue(e is StalledAppException, "a caller is told of the stall, not kept waiting: $e")
            assertTrue("may be stalled" in e.message!!, e.message)
            h.now += 120_000 // past the cooldown and the watcher's backoff
        }
        assertEquals(1, h.dialCount.get(), "dialled once")
        assertEquals(1, h.forwards.active.size, "its forward stays with it")
        answer.complete(Unit)
        delay(100)
        assertEquals("com.example.fixture", h.tried()!!.getOrThrow().hello.packageName)
        assertEquals(1, h.dialCount.get())
    }

    @Test
    fun `a dial still in flight when the process ends is dropped with its forward`() = runBlocking<Unit> {
        val h = Harness()
        h.stalled = kotlinx.coroutines.CompletableDeferred()
        h.tried()
        h.manager.ended(key)
        assertTrue(h.forwards.active.isEmpty(), "${h.forwards.active}")
        h.stalled = null
        assertEquals("com.example.fixture", h.tried()!!.getOrThrow().hello.packageName)
        assertEquals(2, h.dialCount.get())
    }

    @Test
    fun `connect creates a forward and returns a live connection`() = runBlocking {
        val h = Harness()
        val connection = h.manager.connect(key)
        assertEquals("com.example.fixture", connection.hello.packageName)
        assertEquals(1, h.forwards.active.size)
        assertEquals(1, h.dialCount.get())
    }

    @Test
    fun `second connect reuses the managed connection after a successful probe`() = runBlocking {
        val h = Harness()
        val first = h.manager.connect(key)
        val second = h.manager.connect(key)
        assertSame(first, second)
        assertEquals(1, h.dialCount.get())
    }

    @Test
    fun `failed probe on reuse tears down fully and dials fresh`() = runBlocking {
        val h = Harness()
        val first = h.manager.connect(key) as FakeConnection
        first.pingHealthy = false

        val second = h.manager.connect(key)

        assertTrue(first !== second)
        assertEquals(2, h.dialCount.get())
        assertEquals(1, h.forwards.removed.size, "stale forward must be released")
        assertEquals(1, h.forwards.active.size, "fresh forward must exist")
        assertEquals(1, first.closeCount, "stale connection must be closed")
    }

    @Test
    fun `held returns the live connection and never dials`() = runBlocking {
        val h = Harness()
        assertEquals(null, h.manager.held(key), "nothing held: no dial")
        assertEquals(0, h.dialCount.get())
        val first = h.manager.connect(key)
        assertSame(first, h.manager.held(key))
        assertEquals(1, h.dialCount.get())
    }

    @Test
    fun `held on a dead link releases it without dialling or leaving a failure behind`() = runBlocking {
        val h = Harness()
        val first = h.manager.connect(key) as FakeConnection
        first.pingHealthy = false
        h.forwards.refuse = true // the app is gone

        assertEquals(null, h.manager.held(key))
        assertEquals(1, h.dialCount.get(), "no dial to a dead app")
        assertEquals(1, first.closeCount)
        assertEquals(0, h.forwards.active.size)

        // The app restarts right away: the next query connects instead of getting a cached failure.
        h.forwards.refuse = false
        val second = h.manager.connect(key)
        assertTrue(first !== second)
    }

    @Test
    fun `concurrent connects for one key coalesce into a single dial`() = runBlocking {
        val h = Harness()
        h.dialDelay = 0.2.seconds
        val connections = (1..5).map { async { h.manager.connect(key) } }.awaitAll()
        assertEquals(1, h.dialCount.get(), "5 concurrent connects must share one dial")
        connections.forEach { assertSame(connections.first(), it) }
    }

    @Test
    fun `failed connect releases the forward and leaves no half-open state`() = runBlocking {
        val h = Harness()
        h.dialShouldFail = true
        assertFailsWith<ConnectException> { h.manager.connect(key) }
        assertTrue(h.forwards.active.isEmpty(), "no forward may outlive a failed connect")
    }

    @Test
    fun `retry within the cooldown returns the cached failure without redialing`() = runBlocking {
        val h = Harness()
        h.dialShouldFail = true
        assertFailsWith<ConnectException> { h.manager.connect(key) }

        h.now += 500 // inside 2s cooldown
        assertFailsWith<ConnectException> { h.manager.connect(key) }
        assertEquals(1, h.dialCount.get(), "cooldown must suppress the herd")

        h.now += 2_000 // past cooldown
        h.dialShouldFail = false
        val connection = h.manager.connect(key)
        assertEquals("com.example.fixture", connection.hello.packageName)
        assertEquals(2, h.dialCount.get())
    }

    @Test
    fun `app-not-running preflight failure propagates its actionable message`() = runBlocking {
        val h = Harness()
        h.forwards.refuse = true
        val e = assertFailsWith<AppNotRunningException> { h.manager.connect(key) }
        assertTrue("launch it first" in e.message!!)
    }

    @Test
    fun `not running is never cached - an app started right after is connected`() = runBlocking {
        val h = Harness()
        h.forwards.refuse = true
        assertFailsWith<AppNotRunningException> { h.manager.connect(key) }
        h.forwards.refuse = false // the app starts within the cooldown
        h.now += 100
        assertEquals("com.example.fixture", h.manager.connect(key).hello.packageName)
    }

    /**
     * D-050: a process that has just started has no sidekick socket for a moment. A look in that moment
     * (the watcher, a view re-subscribing) must not answer the next call "without DTA" once it listens.
     */
    @Test
    fun `without DTA is never cached - a sidekick that listens right after is connected`() = runBlocking {
        val h = Harness()
        h.forwards.withoutDta = true
        assertFailsWith<AppWithoutDtaException> { h.manager.connect(key) }
        h.forwards.withoutDta = false // the sidekick binds within the cooldown
        h.now += 100
        assertEquals("com.example.fixture", h.manager.connect(key).hello.packageName)
    }

    /**
     * D-050: a connect whose caller was cancelled while it dialled (a subscription that went away as the
     * app restarted) is no failure of the app: the next call dials instead of getting it for the cooldown.
     */
    /** D-050: a cancel is no error of the app. D-414: nor is its dial abandoned, the next call takes it. */
    @Test
    fun `a dial cancelled by its caller leaves no failure - the next call takes the same dial`() = runBlocking {
        val h = Harness()
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        h.stalled = answer
        val first = launch { h.manager.connect(key) }
        delay(50)
        first.cancelAndJoin()
        h.now += 100 // within the cooldown
        assertEquals(null, h.manager.lastError(key))
        launch { delay(50); answer.complete(Unit) }
        assertEquals("com.example.fixture", h.manager.connect(key).hello.packageName)
        assertEquals(1, h.dialCount.get())
    }

    /**
     * D-069: a connect that keeps failing left no trace (the watcher's runCatching, the cached failure), and
     * `dta run` could only say "the daemon did not connect within 30 s". The last error is kept per app for
     * the apps list and logged once per new error; a connection clears it; a cancel is no error of the app.
     */
    @Test
    fun `the last connect error is kept and logged once, a connection clears it, a cancel is none`() = runBlocking<Unit> {
        val h = Harness()
        h.dialShouldFail = true
        assertFailsWith<ConnectException> { h.manager.connect(key) }
        assertTrue("cannot reach sidekick" in h.manager.lastError(key).orEmpty(), "${h.manager.lastError(key)}")
        h.now += 500
        assertFailsWith<ConnectException> { h.manager.connect(key) } // the cached failure
        h.now += 3_000
        assertFailsWith<ConnectException> { h.manager.connect(key) } // dialled again, the same error
        assertEquals(1, h.logged.size, "the same error is logged once: ${h.logged}")
        assertTrue(key.packageName in h.logged.single() && "cannot reach sidekick" in h.logged.single(), h.logged.single())

        h.now += 3_000
        h.forwards.withoutDta = true
        assertFailsWith<AppWithoutDtaException> { h.manager.connect(key) }
        assertTrue("without DTA" in h.manager.lastError(key).orEmpty())
        assertEquals(2, h.logged.size, "a new error is logged: ${h.logged}")

        h.forwards.withoutDta = false
        h.dialShouldFail = false
        h.manager.connect(key)
        assertEquals(null, h.manager.lastError(key), "connected: no error")

        h.manager.close(key)
        h.dialDelay = 5.seconds
        val cancelled = launch { h.manager.connect(key) }
        delay(100)
        cancelled.cancelAndJoin()
        assertEquals(null, h.manager.lastError(key), "a cancelled dial is no error of the app")
    }

    /**
     * D-074: apps left running that nobody selected, whose sidekick does not answer (a frozen background
     * process), were dialled by the watcher every few seconds, each on a new adb forward: 151 tries in
     * 20 min, then the emulator's adbd wedged. A background connect that keeps failing backs off to once
     * a minute; a client's own call still tries after the 2 s cooldown; no try leaves its forward.
     */
    @Test
    fun `a background connect that keeps failing backs off to once a minute, a client's call still tries`() = runBlocking<Unit> {
        val h = Harness()
        h.dialShouldFail = true
        repeat(600) { runCatching { h.manager.connect(key, background = true) }; h.now += 1_000 } // 10 min, once a second
        val dials = h.dialCount.get()
        assertTrue(dials in 8..16, "tries in 10 min backed off (2, 4, 8, 16, 32 s, then 60 s): $dials")
        assertTrue(h.forwards.active.isEmpty(), "no try leaves its forward behind")
        assertEquals(1, h.logged.size, "one failing streak is one log line, whatever port each try had: ${h.logged}")

        h.now += 2_000
        assertFailsWith<ConnectException> { h.manager.connect(key) }
        assertEquals(dials + 1, h.dialCount.get(), "a client's call is not held by the background backoff")
    }

    @Test
    fun `a new socket of the app ends the backoff, and so does a connection`() = runBlocking<Unit> {
        val h = Harness()
        h.dialShouldFail = true
        repeat(5) { runCatching { h.manager.connect(key, background = true, socket = "111") }; h.now += 1_000 }
        val dials = h.dialCount.get()
        runCatching { h.manager.connect(key, background = true, socket = "111") }
        assertEquals(dials, h.dialCount.get(), "the same socket: still backing off")
        h.dialShouldFail = false
        h.manager.connect(key, background = true, socket = "222") // the app restarted: a new socket, tried at once
        assertEquals(dials + 1, h.dialCount.get())

        h.manager.close(key)
        h.dialShouldFail = true
        runCatching { h.manager.connect(key, background = true, socket = "222") }
        h.now += 2_000
        runCatching { h.manager.connect(key, background = true, socket = "222") }
        assertEquals(dials + 3, h.dialCount.get(), "after a connection the streak starts again at 2 s")
    }

    @Test
    fun `close releases connection and forward`() = runBlocking {
        val h = Harness()
        val connection = h.manager.connect(key) as FakeConnection
        h.manager.close(key)
        assertEquals(1, connection.closeCount)
        assertTrue(h.forwards.active.isEmpty())

        // Next connect dials fresh.
        h.manager.connect(key)
        assertEquals(2, h.dialCount.get())
    }

    @Test
    fun `connections to different keys are independent`() = runBlocking {
        val h = Harness()
        val otherKey = ConnectionKey("emulator-5554", "com.example.other")
        val a = h.manager.connect(key)
        val b = h.manager.connect(otherKey)
        assertTrue(a !== b)
        assertEquals(2, h.forwards.active.size)
    }

    /** `daemon stop` while an app is being dialled: the dial's forward is removed all the same, and none is made after. */
    @Test
    fun `shutdown leaves no forward behind, of a dial in flight either`() = runBlocking {
        val forwards = FakeForwards()
        val dialing = kotlinx.coroutines.CompletableDeferred<Unit>()
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        val manager = SidekickConnectionManager(
            forwardOps = ForwardOps(forwards::forward, forwards::remove),
            connector = { k, _ -> dialing.complete(Unit); answer.await(); FakeConnection(k.packageName) },
            probe = { true },
            shutdownWait = 200.milliseconds,
        )
        val dial = launch { runCatching { manager.connect(key) } }
        dialing.await()
        manager.shutdown()
        assertEquals(emptyMap(), forwards.active, "removed though the dial has not ended")
        answer.complete(Unit)
        dial.join()
        assertTrue(manager.openKeys().isEmpty())
        runCatching { manager.connect(ConnectionKey(key.serial, "com.example.other")) }
        assertEquals(emptyMap(), forwards.active)
        assertEquals(1, forwards.removed.distinct().size, "no forward was made after shutdown")
    }

    @Test
    fun `shutdown waits for a forward being made and removes it`() = runBlocking {
        val forwards = FakeForwards()
        val making = java.util.concurrent.CountDownLatch(1)
        val manager = SidekickConnectionManager(
            forwardOps = ForwardOps({ k -> making.countDown(); Thread.sleep(150); forwards.forward(k) }, forwards::remove),
            connector = { k, _ -> FakeConnection(k.packageName) },
            probe = { true },
        )
        val dial = launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { manager.connect(key) } }
        making.await()
        manager.shutdown()
        assertEquals(emptyMap(), forwards.active)
        assertEquals(1, forwards.removed.size)
        dial.join()
    }
}
