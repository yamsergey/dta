package io.yamsergey.dta.studio

import io.yamsergey.dta.client.DaemonClient
import io.yamsergey.dta.client.DaemonStartException
import io.yamsergey.dta.client.VersionConflictException
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.ops.DaemonMethods
import io.yamsergey.dta.protocol.ops.VersionIdentity
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DaemonSessionTest {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @AfterTest
    fun tearDown() {
        scope.cancel()
        daemon.close()
    }

    private suspend fun <T> DaemonSession.awaitState(match: (DaemonSession.State) -> T?): T =
        withTimeout(5_000) { state.first { match(it) != null }.let(match)!! }

    @Test
    fun `connects as the IDE and says which daemon`() = runBlocking<Unit> {
        val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope).also { it.start() }
        val connected = session.awaitState { it as? DaemonSession.State.Connected }
        assertEquals("0.1.0 (build 2026-10-28T10:00:00Z)", connected.version)
    }

    // D-096: the plugin built after a touch-and-revert (later build time) and the CLI's daemon built before it (one
    // content): the plugin's handshake takes the daemon as its own, neither a conflict nor a replacement; and the other way.
    @Test
    fun `the plugin connects to a daemon of its own content whatever the build times`() = runBlocking<Unit> {
        for (pluginBuild in listOf("2026-10-29T10:00:00Z", "2026-10-27T10:00:00Z")) {
            val cli = TestDaemon(identity = VersionIdentity("0.1.0", "2026-10-28T10:00:00Z", 1, content = "c1"))
            try {
                val launcher = io.yamsergey.dta.client.DaemonLauncher(
                    io.yamsergey.dta.client.DtaHome(cli.home), io.yamsergey.dta.client.VersionInfo("0.1.0", pluginBuild, "abc", content = "c1"),
                    spawner = { _, _, _ -> error("the plugin must not start a daemon") },
                )
                val session = DaemonSession(connect = { launcher.ensure(ClientKind.IDE) }, scope = scope).also { it.start() }
                val connected = session.awaitState { it as? DaemonSession.State.Connected }
                assertEquals("0.1.0 (build 2026-10-28T10:00:00Z)", connected.version, "plugin build $pluginBuild")
                assertEquals(emptyList(), connected.statements.filter { "replaced" in it }, "plugin build $pluginBuild")
                session.dispose()
            } finally { cli.close() }
        }
    }

    @Test
    fun `a newer daemon is a conflict with its message, a failed start a failure that can be retried`() = runBlocking<Unit> {
        val attempts = AtomicInteger()
        val session = DaemonSession(connect = {
            when (attempts.incrementAndGet()) {
                1 -> throw VersionConflictException(VersionIdentity("0.11.0", "b", 1), VersionIdentity("0.10.0", "a", 1))
                2 -> throw DaemonStartException("The DTA daemon did not start; see /home/.dta/daemon/daemon.log")
                else -> daemon.connect(ClientKind.IDE)
            }
        }, scope = scope)
        session.start()
        val conflict = session.awaitState { it as? DaemonSession.State.Conflict }
        assertTrue("0.11.0" in conflict.message, conflict.message)
        session.retry()
        val failed = session.awaitState { it as? DaemonSession.State.Failed }
        assertTrue("daemon.log" in failed.message)
        session.retry()
        session.awaitState<DaemonSession.State.Connected> { it as? DaemonSession.State.Connected }
    }

    @Test
    fun `replaced by a newer daemon, it says so and connects again`() = runBlocking<Unit> {
        val connects = AtomicInteger()
        val session = DaemonSession(connect = { connects.incrementAndGet(); daemon.connect(ClientKind.IDE) }, scope = scope).also { it.start() }
        session.awaitState<DaemonSession.State.Connected> { it as? DaemonSession.State.Connected }
        val other: DaemonClient = daemon.connect(ClientKind.CLI).client
        other.request(DaemonMethods.REPLACE, DaemonClient.replaceParams(VersionIdentity("0.1.0", "2026-12-31T00:00:00Z", 1)))
        val again = session.awaitState { (it as? DaemonSession.State.Connected)?.takeIf { connects.get() == 2 } }
        assertTrue(again.statements.any { "replaced by 0.1.0 (build 2026-12-31T00:00:00Z)" in it }, "${again.statements}")
    }

    /**
     * D-065 (robot): a replaced daemon answers for a moment after it said so (it stops ~100 ms later), and
     * the replacer starts its own one only after that. Reconnecting at once joined the dying daemon (its stop
     * read "stopped" with Start); reconnecting once it was gone started this IDE's own daemon beside the
     * replacer's ("another DTA daemon serves …"). The reconnect waits for the daemon the replacement named.
     */
    @Test
    fun `after a replacement the reconnect waits for the daemon that replaced it`() = runBlocking<Unit> {
        val by = VersionIdentity("0.1.0", "2026-12-31T00:00:00Z", 1)
        val newer = TestDaemon(identity = by)
        try {
            val oldGone = java.util.concurrent.atomic.AtomicBoolean(false)
            val connects = AtomicInteger()
            val running = { if (oldGone.get()) newer else daemon }
            val session = DaemonSession(
                connect = { connects.incrementAndGet(); running().connect(ClientKind.IDE) },
                scope = scope,
                conflicting = { running().connect(ClientKind.IDE).client },
            ).also { it.start() }
            session.awaitState<DaemonSession.State.Connected> { it as? DaemonSession.State.Connected }
            daemon.connect(ClientKind.CLI).client.request(DaemonMethods.REPLACE, DaemonClient.replaceParams(by))
            kotlinx.coroutines.delay(300)
            daemon.server.stop("replaced by ${by.display}")
            oldGone.set(true)
            val again = session.awaitState { (it as? DaemonSession.State.Connected)?.takeIf { c -> c.statements.any { s -> "replaced by" in s } } }
            assertEquals(2, connects.get(), "${again.statements}")
            assertEquals(by, again.client.daemon.identity)
            kotlinx.coroutines.delay(300)
            assertIs<DaemonSession.State.Connected>(session.state.value)
        } finally {
            newer.close()
        }
    }

    @Test
    fun `a stopped daemon is stated and not restarted behind the person's back`() = runBlocking<Unit> {
        val connects = AtomicInteger()
        val session = DaemonSession(connect = { connects.incrementAndGet(); daemon.connect(ClientKind.IDE) }, scope = scope).also { it.start() }
        session.awaitState<DaemonSession.State.Connected> { it as? DaemonSession.State.Connected }
        daemon.server.stop("stopped by a client (cli)")
        val stopped = session.awaitState { it as? DaemonSession.State.Failed }
        assertTrue("stopped by a client" in stopped.message, stopped.message)
        assertEquals("Start", stopped.action)
        assertEquals(1, connects.get())
    }

    // D-222: the daemon this IDE lost is stated; when another client (the plugin's own agent server, a CLI) starts
    // one on the same home, the IDE takes it up by itself instead of staying on "stopped" until Start.
    @Test
    fun `a stopped daemon is taken up again when another client starts one on the same home`() = runBlocking<Unit> {
        val second = TestDaemon()
        try {
            val running = java.util.concurrent.atomic.AtomicBoolean(false)
            val connects = AtomicInteger()
            val session = DaemonSession(
                connect = { if (connects.incrementAndGet() == 1) daemon.connect(ClientKind.IDE) else second.connect(ClientKind.IDE) },
                scope = scope,
                conflicting = { if (running.get()) second.connect(ClientKind.IDE).client else null },
                rejoinPollMs = 50,
            ).also { it.start() }
            session.awaitState<DaemonSession.State.Connected> { it as? DaemonSession.State.Connected }
            daemon.server.stop("stopped by a client (cli)")
            session.awaitState { it as? DaemonSession.State.Failed }
            kotlinx.coroutines.delay(200)
            assertEquals(1, connects.get(), "nothing runs: not restarted behind the person's back")
            running.set(true)
            val again = session.awaitState { (it as? DaemonSession.State.Connected)?.takeIf { connects.get() == 2 } }
            assertTrue(again.statements.any { "running again" in it }, "${again.statements}")
        } finally { second.close() }
    }

     @Test
    fun `a daemon that vanishes without a word is stated as lost, with a retry`() = runBlocking<Unit> {
        val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope).also { it.start() }
        session.awaitState<DaemonSession.State.Connected> { it as? DaemonSession.State.Connected }
        daemon.server.stop(null)
        val lost = session.awaitState { it as? DaemonSession.State.Failed }
        assertTrue("connection" in lost.message, lost.message)
        assertEquals("Retry", lost.action)
    }

    /**
     * D-065: a CLI of another build replaced the plugin's daemon (the plugin is now older: a conflict),
     * then `dta daemon stop` stopped that newer one. The conflict is no longer true: the plugin says the
     * daemon stopped and offers Start (never error-free silence, never a restart behind the person's back),
     * and Start connects again.
     */
    @Test
    fun `a conflict follows the newer daemon - its stop is stated with Start, and Start connects again`() = runBlocking<Unit> {
        val newer = TestDaemon(identity = VersionIdentity("0.1.0", "2026-12-31T00:00:00Z", 1))
        try {
            val connects = AtomicInteger()
            val following = kotlinx.coroutines.CompletableDeferred<Unit>()
            val conflict = VersionConflictException(VersionIdentity("0.1.0", "2026-12-31T00:00:00Z", 1), VersionIdentity("0.1.0", "2026-10-28T10:00:00Z", 1), ClientKind.IDE)
            lateinit var session: DaemonSession
            session = DaemonSession(
                connect = { if (connects.incrementAndGet() == 2) throw conflict else daemon.connect(ClientKind.IDE) },
                scope = scope,
                // Awaited once as the replacement, then followed as the conflict: the stop comes once it is followed.
                conflicting = { newer.connect(ClientKind.IDE).client.also { if (session.state.value is DaemonSession.State.Conflict) following.complete(Unit) } },
            ).also { it.start() }
            session.awaitState<DaemonSession.State.Connected> { it as? DaemonSession.State.Connected }
            daemon.connect(ClientKind.CLI).client.request(DaemonMethods.REPLACE, DaemonClient.replaceParams(VersionIdentity("0.1.0", "2026-12-31T00:00:00Z", 1)))
            session.awaitState { it as? DaemonSession.State.Conflict }
            withTimeout(5_000) { following.await() }
            newer.server.stop("stopped by a client (cli)")
            val stopped = session.awaitState { it as? DaemonSession.State.Failed }
            assertTrue("stopped by a client" in stopped.message, stopped.message)
            assertEquals("Start", stopped.action)
            assertEquals(2, connects.get(), "not restarted behind the person's back")
            session.retry()
            session.awaitState { (it as? DaemonSession.State.Connected)?.takeIf { connects.get() == 3 } }
        } finally {
            newer.close()
        }
    }

    @Test
    fun `a conflict whose newer daemon is replaced by this version connects again by itself`() = runBlocking<Unit> {
        val newer = TestDaemon(identity = VersionIdentity("0.1.0", "2026-12-31T00:00:00Z", 1))
        val mine = TestDaemon(identity = VersionIdentity("0.1.0", "2027-01-01T00:00:00Z", 1))
        val replaced = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            val connects = AtomicInteger()
            val following = kotlinx.coroutines.CompletableDeferred<Unit>()
            val conflict = VersionConflictException(VersionIdentity("0.1.0", "2026-12-31T00:00:00Z", 1), VersionIdentity("0.1.0", "2026-10-28T10:00:00Z", 1), ClientKind.IDE)
            val session = DaemonSession(
                connect = { if (connects.incrementAndGet() == 1) throw conflict else mine.connect(ClientKind.IDE) },
                scope = scope,
                conflicting = { (if (replaced.get()) mine else newer).connect(ClientKind.IDE).client.also { following.complete(Unit) } },
            ).also { it.start() }
            session.awaitState { it as? DaemonSession.State.Conflict }
            withTimeout(5_000) { following.await() }
            replaced.set(true)
            newer.connect(ClientKind.CLI).client.request(DaemonMethods.REPLACE, DaemonClient.replaceParams(VersionIdentity("0.1.0", "2027-01-01T00:00:00Z", 1)))
            session.awaitState { (it as? DaemonSession.State.Connected)?.takeIf { connects.get() == 2 } }
        } finally {
            newer.close()
            mine.close()
        }
    }

    @Test
    fun `a conflict whose newer daemon is already gone is stated as lost, with a retry`() = runBlocking<Unit> {
        val conflict = VersionConflictException(VersionIdentity("0.1.0", "2026-12-31T00:00:00Z", 1), VersionIdentity("0.1.0", "2026-10-28T10:00:00Z", 1), ClientKind.IDE)
        val session = DaemonSession(connect = { throw conflict }, scope = scope, conflicting = { null }).also { it.start() }
        val lost = session.awaitState { it as? DaemonSession.State.Failed }
        assertTrue("connection" in lost.message, lost.message)
        assertEquals("Retry", lost.action)
    }

    @Test
    fun `a conflict names the plugin, not the CLI`() {
        val message = VersionConflictException(VersionIdentity("0.11.0", "b", 1), VersionIdentity("0.10.0", "a", 1), ClientKind.IDE).message!!
        assertTrue("this DTA plugin" in message && "Update the DTA plugin" in message, message)
        assertTrue("dta daemon stop" in message, message)
    }

    @Test
    fun `dispose closes the connection and leaves the daemon running`() = runBlocking<Unit> {
        val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope).also { it.start() }
        val connected = session.awaitState { it as? DaemonSession.State.Connected }
        session.dispose()
        withTimeout(5_000) { while (connected.client.goneReason == null) kotlinx.coroutines.delay(20) }
        val probe = daemon.connect(ClientKind.CLI).client
        assertIs<kotlinx.serialization.json.JsonObject>(probe.call("daemon.status").result)
    }
}
