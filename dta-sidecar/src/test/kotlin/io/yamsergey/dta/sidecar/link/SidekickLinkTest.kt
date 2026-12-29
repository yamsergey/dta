package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.rpc.MethodRegistry
import io.yamsergey.dta.sidecar.ui.network.FakeNetworkApi
import io.yamsergey.dta.protocol.rpc.RpcConnectionLostException
import io.yamsergey.dta.protocol.rpc.ServerSession
import io.yamsergey.dta.protocol.rpc.ServerSessionConnectionListener
import io.yamsergey.dta.protocol.rpc.SessionIdentity
import io.yamsergey.dta.protocol.wire.WebSocketConnection
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The link's state machine (data-model "Link state"): connecting -> running | paused (the app's process is there, no
 * hello in time) | notRunning (no main process); retried only while a screen is shown; the recorded run stands in
 * when the app is not running or paused. A fake socket, a fake process list and a fake clock; a real server session
 * answers the hello.
 */
class SidekickLinkTest {
    private val pkg = "com.example.fixture"

    /** The app's side: a real hello-gated session on a loopback socket. */
    private class FakeApp : AutoCloseable {
        val hellos = CopyOnWriteArrayList<String>()
        val registry = MethodRegistry().apply { register("echo") { it.params ?: JsonPrimitive("empty") } }
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val sessions = CopyOnWriteArrayList<ServerSession>()
        @Volatile var answers = true
        /** The open connections say nothing any more. */
        @Volatile var mute = false
        private val muted = java.util.Collections.synchronizedSet(HashSet<Any>())
        private val openNow = CopyOnWriteArrayList<Any>()
        fun muteOpenOnly() { mute = false; muted.addAll(openNow) }

        init {
            Thread({
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: Exception) { break }
                    sockets += socket
                    if (!answers) { waiting += socket; continue } // accepted and not answered: what a stalled process does
                    serve(socket)
                }
            }, "fake-accept").apply { isDaemon = true; start() }
        }

        private val waiting = CopyOnWriteArrayList<Socket>()

        /** The process runs again: what waited in its backlog is answered. */
        fun resume() {
            answers = true
            mute = false
            waiting.toList().also { waiting.removeAll(it) }.forEach(::serve)
        }

        private fun serve(socket: Socket) {
                    Thread({
                        val delegate = ServerSessionConnectionListener(SessionIdentity("com.example.fixture", "9.9.9"), registry) { sessions += it }
                        WebSocketConnection(socket.getInputStream(), socket.getOutputStream(), object : WebSocketConnection.Listener {
                            override fun onOpen(connection: WebSocketConnection) { openNow.add(connection); delegate.onOpen(connection) }
                            override fun onText(connection: WebSocketConnection, text: String) {
                                if ("\"hello\"" in text) hellos += text
                                if (!mute && connection !in muted) delegate.onText(connection, text)
                            }
                        }).run()
                    }, "fake-app").apply { isDaemon = true; start() }
        }

        fun opener(): SocketOpener = SocketOpener {
            val s = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            LinkSocket(s.getInputStream(), s.getOutputStream()) { runCatching { s.close() } }
        }

        /** The process dies: every connection is cut. */
        fun cutAll() { sockets.forEach { runCatching { it.close() } } }

        override fun close() { server.close(); cutAll() }
    }

    private class FakeClock : Scheduler {
        class Task(val at: Long, val run: () -> Unit) { var cancelled = false }
        var now = 0L
        val tasks = ArrayList<Task>()
        override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
            val t = Task(now + delayMs, task)
            tasks += t
            return Cancellable { t.cancelled = true }
        }
        val pending: List<Task> get() = tasks.filter { !it.cancelled }
        fun advance(ms: Long) {
            now += ms
            val due = tasks.filter { !it.cancelled && it.at <= now }
            tasks.removeAll(due)
            due.forEach { it.run() }
        }
    }

    private val apps = ArrayList<FakeApp>()
    private val links = ArrayList<SidekickLink>()
    private val processes = HashSet<String>()
    private var frozen = false
    private val clock = FakeClock()
    private val seen = CopyOnWriteArrayList<LinkState>()

    private fun app() = FakeApp().also { apps += it }

    private var onMain = { false }
    @Volatile private var answers = 0

    private fun link(opener: SocketOpener, recorded: () -> RecordedRun? = { null }, helloTimeoutMs: Long = 400) =
        SidekickLink(
            packageName = pkg,
            processes = object : ProcessList {
                override fun running() = processes.toSet()
                override fun frozen(processName: String) = frozen
            },
            opener = opener,
            recorded = recorded,
            scheduler = clock,
            execute = { it() },
            clientVersion = "1.2.3",
            helloTimeoutMs = helloTimeoutMs,
            retryMs = 5_000,
            probeTimeoutMs = 300,
            now = { clock.now },
            onStatus = { seen += it.state },
            onAnswer = { answers++ },
            onMainThread = { onMain() },
        ).also { links += it }

    /** The held dial's answer comes on its own thread. */
    private fun awaitRunning(l: SidekickLink) {
        val until = System.currentTimeMillis() + 3_000
        while (l.status.state != LinkState.RUNNING && System.currentTimeMillis() < until) Thread.sleep(10)
    }

    @AfterTest
    fun tearDown() { links.forEach { runCatching { it.close() } }; apps.forEach { runCatching { it.close() } } }

    /** DELTA17: the keep-alive binds only an app the link has heard. */
    @Test
    fun `a hello and a screen shown again are answers, a silent app gives none`() {
        val a = app()
        processes += pkg
        val l = link(a.opener(), helloTimeoutMs = 300)
        l.screenShown()
        assertEquals(1, answers, "the hello")
        l.screenHidden()
        l.screenShown()
        assertEquals(2, answers, "asked at once when a screen is shown again, not after the probe's interval")
        l.screenHidden()
        a.mute = true
        a.answers = false
        l.screenShown()
        assertEquals(2, answers)
        assertEquals(LinkState.PAUSED to true, l.status.state to l.status.silent)
    }

    /** D-413: nothing asks an idle screen's app anything, so a stall was said only after a tap or a tab change. */
    @Test
    fun `a shown screen finds out by itself that the app stopped answering, within 30 s`() {
        val a = app()
        processes += pkg
        val l = link(a.opener(), helloTimeoutMs = 300)
        l.screenShown()
        assertEquals(LinkState.RUNNING, l.status.state)
        repeat(12) { clock.advance(1_000) }
        assertEquals(LinkState.RUNNING, l.status.state, "an app that answers stays running")
        assertEquals(1, a.hellos.size, "and is not dialled again")
        a.mute = true
        a.answers = false
        var seconds = 0
        while (l.status.state == LinkState.RUNNING && seconds < 30) { clock.advance(1_000); seconds++ }
        assertEquals(LinkState.PAUSED, l.status.state, "said within $seconds s")
        assertTrue(l.status.silent)
    }

    /** A read started by a tap, in flight on its own thread until the link ends it. */
    private fun inFlight(a: FakeApp, l: SidekickLink): Pair<Thread, () -> Throwable?> {
        val asked = java.util.concurrent.CountDownLatch(1)
        a.registry.register("page") { asked.countDown(); Thread.sleep(3_000); JsonPrimitive("late") }
        var failed: Throwable? = null
        val read = Thread { failed = runCatching { l.call("page", timeoutMs = 10_000) }.exceptionOrNull() }.apply { start() }
        assertTrue(asked.await(2, java.util.concurrent.TimeUnit.SECONDS))
        return read to { read.join(2_000); failed }
    }

    /** D-415: the check that finds a stalled app cuts the connection; the read in flight on it said "closed by this side". */
    @Test
    fun `a read ended because the app stalled under it says the app did not answer`() {
        val a = app()
        processes += pkg
        val l = link(a.opener(), helloTimeoutMs = 300)
        l.screenShown()
        val (_, outcome) = inFlight(a, l)
        a.mute = true
        a.answers = false
        repeat(12) { clock.advance(1_000) }
        val said = outcome()
        assertTrue(said is NotRunningException && said.message!!.startsWith("the app did not answer"), "$said")
    }

    /** D-415: and when another call's timeout is what cuts it. */
    @Test
    fun `a read cut by another call's timeout says what happened to the app`() {
        for (stalled in listOf(true, false)) {
            val a = app()
            processes += pkg
            val l = link(a.opener(), helloTimeoutMs = 300)
            l.connect()
            a.registry.register("hang") { Thread.sleep(3_000); JsonPrimitive("late") }
            val (_, outcome) = inFlight(a, l)
            if (stalled) a.answers = false
            runCatching { l.call("hang", timeoutMs = 150) }
            val said = outcome()
            if (stalled) assertTrue(said is NotRunningException && said.message!!.startsWith("the app did not answer"), "$said")
            else assertTrue(said is AppBusyException, "the app says hello, it is only slow: $said")
        }
    }

    /** A connection whose reader is busy says nothing for a while; a fresh hello shows the app is there, and nothing is cut. */
    @Test
    fun `a busy connection is not taken for a stalled app`() {
        val a = app()
        processes += pkg
        val l = link(a.opener(), helloTimeoutMs = 2_000)
        l.screenShown()
        val opened = a.hellos.size
        // The fresh connection answers: only the open one is mute.
        a.muteOpenOnly()
        repeat(12) { clock.advance(1_000) }
        assertEquals(LinkState.RUNNING, l.status.state)
        assertEquals(opened + 1, a.hellos.size, "asked once more with a fresh hello")
        assertEquals(listOf(LinkState.CONNECTING, LinkState.RUNNING), seen)
    }

    /**
     * A stopped process takes no connection from its socket's backlog, closed ones neither: one dial every 5 s filled it in
     * four minutes, and the next connect (adbd's, for the computer) blocked, taking all of adb with it (seen on the device).
     */
    @Test
    fun `a stalled app is dialled once and waited for, however long it stalls`() {
        val a = app().also { it.answers = false }
        processes += pkg
        var opened = 0
        val opener = a.opener()
        val l = link(SocketOpener { opened++; opener.open() }, helloTimeoutMs = 300)
        l.screenShown()
        assertEquals(LinkState.PAUSED, l.status.state)
        repeat(60) { clock.advance(5_000) }
        assertEquals(LinkState.PAUSED, l.status.state)
        assertTrue(l.status.silent)
        assertEquals(1, opened, "dialled once")
        a.resume()
        awaitRunning(l)
        assertEquals(LinkState.RUNNING, l.status.state, "the same dial is answered when the app runs again")
        assertEquals(1, opened)
    }

    @Test
    fun `no main process is notRunning and nothing is opened`() {
        var opened = 0
        val l = link(SocketOpener { opened++; throw IOException("no") })
        processes += "$pkg:dta" // only the sidecar's own process
        l.connect()
        assertEquals(LinkState.NOT_RUNNING, l.status.state)
        assertEquals(0, opened, "no socket is opened for an app that is not running")
        assertEquals(listOf(LinkState.CONNECTING, LinkState.NOT_RUNNING), seen)
    }

    @Test
    fun `the main process answering hello is running, and the hello names the sidecar`() {
        val a = app()
        processes += pkg
        val l = link(a.opener())
        l.connect()
        assertEquals(LinkState.RUNNING, l.status.state)
        assertEquals(listOf(LinkState.CONNECTING, LinkState.RUNNING), seen)
        assertEquals("com.example.fixture", l.status.hello!!.packageName)
        assertTrue(a.hellos.single().contains("\"dta-sidecar\""), a.hellos.single())
        val params = buildJsonObject { put("a", 1) }
        assertEquals(params, l.call("echo", params).result)
        assertNull(l.recordedRun(), "a running app answers itself: no recorded run")
    }

    @Test
    fun `a process that does not say hello in time is paused`() {
        val a = app().also { it.answers = false }
        processes += pkg
        val started = System.nanoTime()
        val l = link(a.opener(), helloTimeoutMs = 300)
        l.connect()
        assertEquals(LinkState.PAUSED, l.status.state)
        assertTrue(l.status.reason!!.isNotBlank(), "the reason is stated")
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000, "it does not wait for ever")
    }

    /** D-404: the process is there and nothing froze it; the failed read says it did not answer, not that it is not running. */
    @Test
    fun `a call to an app that does not answer says so`() {
        val a = app().also { it.answers = false }
        processes += pkg
        val l = link(a.opener(), helloTimeoutMs = 300)
        l.connect()
        val said = assertFailsWith<NotRunningException> { l.call("echo") }.message!!
        assertTrue(said.startsWith("the app did not answer (No WebSocket upgrade within 300 ms)"), said)
        assertTrue(l.status.silent, "the screens say it did not answer")
        // Frozen by Android is another thing, and keeps its words.
        frozen = true
        l.connect()
        val paused = assertFailsWith<NotRunningException> { l.call("echo") }.message!!
        assertTrue("paused" in paused && "frozen by Android" in paused, paused)
        assertTrue(!l.status.silent)
    }

    /** The Android views have no JVM harness: what they say for a stalled app is read from their sources. */
    @Test
    fun `the top bar and the banners have their own words for a stalled app`() {
        val ui = "src/main/kotlin/io/yamsergey/dta/sidecar/ui/"
        fun read(f: String) = java.io.File(f).readText()
        assertTrue("status.silent" in read(ui + "MainActivity.kt") && "dta_sidecar_state_silent" in read(ui + "MainActivity.kt"), "top bar")
        assertTrue("dta_sidecar_note_silent" in read(ui + "network/NetworkScreen.kt") && "dta_sidecar_rules_note_silent" in read(ui + "network/NetworkScreen.kt"), "banners")
        assertTrue("link.status.silent" in read(ui + "rules/AddRuleSheet.kt"), "the rule form")
        assertTrue("paused" !in Regex("dta_sidecar_[a-z_]*silent\">([^<]*)<").findAll(read("src/main/res/values/strings.xml")).joinToString { it.groupValues[1] })
    }

    @Test
    fun `a refused connection of a present process is paused too`() {
        processes += pkg
        val l = link(SocketOpener { throw IOException("connection refused") })
        l.connect()
        assertEquals(LinkState.PAUSED, l.status.state)
        assertTrue(l.status.reason!!.contains("refused"))
        assertTrue(l.status.silent, "nothing froze it")
    }

    @Test
    fun `a running link whose app dies is notRunning, whose app freezes is paused`() {
        val a = app()
        processes += pkg
        val l = link(a.opener())
        l.connect()
        assertEquals(LinkState.RUNNING, l.status.state)
        processes -= pkg
        a.cutAll()
        waitFor { l.status.state == LinkState.NOT_RUNNING }
        assertFailsWith<NotRunningException> { l.call("echo") }

        val b = app()
        processes += pkg
        val l2 = link(b.opener())
        l2.connect()
        assertEquals(LinkState.RUNNING, l2.status.state)
        frozen = true
        b.cutAll() // the process is still listed, and frozen
        waitFor { l2.status.state == LinkState.PAUSED }
    }

    @Test
    fun `a killed app still listed for a moment is never called paused`() {
        val a = app()
        processes += pkg
        val l = link(a.opener())
        l.screenShown()
        assertEquals(LinkState.RUNNING, l.status.state)
        a.cutAll() // kill -9: the socket ends before the system stops listing the process
        waitFor { l.status.state != LinkState.RUNNING }
        assertEquals(LinkState.CONNECTING, l.status.state)
        processes -= pkg
        clock.advance(500)
        assertEquals(LinkState.NOT_RUNNING, l.status.state)
        assertTrue(LinkState.PAUSED !in seen, "$seen")
    }

    @Test
    fun `a process that goes while it is being connected to is notRunning`() {
        processes += pkg
        val l = link(SocketOpener { processes -= pkg; throw IOException("connection refused") })
        l.connect()
        assertEquals(LinkState.NOT_RUNNING, l.status.state)
    }

    @Test
    fun `a zombie or a dead process is not one that runs`() {
        assertTrue(deadStat("123 (com.example) Z 1 1"))
        assertTrue(deadStat("123 (a) b) X 1 1"))
        assertTrue(!deadStat("123 (com.example) S 1 1"))
        assertTrue(!deadStat("123 (Z) R 1 1"))
    }

    @Test
    fun `retries run only while a screen is shown`() {
        val a = app().also { it.answers = false }
        processes += pkg
        val l = link(a.opener(), helloTimeoutMs = 100)
        assertTrue(clock.pending.isEmpty(), "nothing is scheduled before a screen is shown")
        l.connect() // no screen: one attempt, no retry
        assertEquals(LinkState.PAUSED, l.status.state)
        assertTrue(clock.pending.isEmpty(), "a failed attempt with no screen shown does not retry")

        l.screenShown() // resume: an attempt now
        assertEquals(LinkState.PAUSED, l.status.state)
        assertEquals(1, clock.pending.size, "the next retry is queued")
        assertEquals(5_000, clock.pending.single().at - clock.now)

        l.screenHidden()
        assertTrue(clock.pending.isEmpty(), "hiding the screen cancels the retry")
        clock.advance(60_000)
        assertEquals(LinkState.PAUSED, l.status.state)
    }

    @Test
    fun `a retry that gets hello is running and the retries stop`() {
        val a = app().also { it.answers = false }
        processes += pkg
        val l = link(a.opener(), helloTimeoutMs = 100)
        l.screenShown()
        assertEquals(LinkState.PAUSED, l.status.state)
        a.resume()
        awaitRunning(l)
        assertEquals(LinkState.RUNNING, l.status.state)
        assertEquals(1, a.hellos.size, "a running link is not connected again")
    }

    @Test
    fun `a retry of a paused or stopped app does not flash connecting`() {
        val a = app().also { it.answers = false }
        processes += pkg
        val l = link(a.opener(), helloTimeoutMs = 100)
        l.screenShown()
        assertEquals(listOf(LinkState.CONNECTING, LinkState.PAUSED), seen)
        clock.advance(5_000)
        clock.advance(5_000)
        assertEquals(listOf(LinkState.CONNECTING, LinkState.PAUSED), seen.filterIndexed { i, s -> i < 2 || s != LinkState.PAUSED }.take(2), "the first attempt says connecting")
        assertTrue(seen.drop(2).none { it == LinkState.CONNECTING }, "retries keep the state they had: $seen")
    }

    @Test
    fun `an app that starts while the screen is shown is found by the next retry`() {
        val a = app()
        val l = link(a.opener())
        l.screenShown()
        assertEquals(LinkState.NOT_RUNNING, l.status.state)
        assertEquals(1, clock.pending.size)
        processes += pkg
        clock.advance(5_000)
        assertEquals(LinkState.RUNNING, l.status.state)
    }

    @Test
    fun `showing the screen again while running does not reconnect`() {
        val a = app()
        processes += pkg
        val l = link(a.opener())
        l.screenShown()
        assertEquals(LinkState.RUNNING, l.status.state)
        val first = l.status.hello
        l.screenHidden()
        l.screenShown()
        assertEquals(1, a.hellos.size, "one hello: the link was kept")
        assertSame(first, l.status.hello)
    }

    @Test
    fun `the recorded run stands in when the app is not running or paused`() {
        val run = RecordedRun.empty()
        val a = app().also { it.answers = false }
        val l = link(a.opener(), recorded = { run }, helloTimeoutMs = 100)
        assertNull(l.recordedRun(), "not decided yet: connecting is not a reason to show old data")
        processes += pkg
        l.connect()
        assertEquals(LinkState.PAUSED, l.status.state)
        assertSame(run, l.recordedRun())
        processes -= pkg
        l.connect()
        assertEquals(LinkState.NOT_RUNNING, l.status.state)
        assertSame(run, l.recordedRun())
    }

    @Test
    fun `a server that refuses the protocol version is incompatible, not paused`() {
        val a = FakeApp().also { apps += it }
        // An older sidekick answers hello with a version error: stated as what it is.
        val old = ServerSocket(0, 5, InetAddress.getLoopbackAddress()).also { s -> Thread({
            val c = s.accept()
            WebSocketConnection(c.getInputStream(), c.getOutputStream(), ServerSessionConnectionListener(SessionIdentity(pkg, "0.9", protocolVersion = 1), a.registry)).run()
        }, "old-app").apply { isDaemon = true; start() } }
        processes += pkg
        val l = link(SocketOpener {
            val s = Socket(InetAddress.getLoopbackAddress(), old.localPort)
            LinkSocket(s.getInputStream(), s.getOutputStream()) { runCatching { s.close() } }
        })
        l.connect()
        old.close()
        assertEquals(LinkState.INCOMPATIBLE, l.status.state)
        assertNotNull(l.status.reason)
    }

    @Test
    fun `a call that gets no answer means Android froze the app so the link is paused, closed, and the recorded run stands in`() {
        val a = app()
        a.registry.register("hang") { Thread.sleep(1_500); JsonPrimitive("late") }
        processes += pkg
        val recorded = RecordedRun.empty()
        val l = link(a.opener(), recorded = { recorded })
        l.connect()
        assertEquals(LinkState.RUNNING, l.status.state)
        a.answers = false // frozen: it answers no new connection either
        val failure = assertFailsWith<NotRunningException> { l.call("hang", timeoutMs = 150) }
        assertEquals(LinkState.PAUSED, failure.status.state)
        assertEquals(LinkState.PAUSED, l.status.state)
        assertNotNull(l.status.reason, "says why: the new connection got no hello")
        assertSame(recorded, l.recordedRun(), "what the app recorded stands in")
        assertEquals(LinkState.PAUSED, seen.last())
        // Nothing to call on: the next call says so at once instead of waiting again.
        val started = System.nanoTime()
        assertFailsWith<NotRunningException> { l.call("echo", timeoutMs = 5_000) }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000)
    }

    @Test
    fun `a slow answer from an app that still says hello is not a freeze`() {
        val a = app()
        a.registry.register("slow") { Thread.sleep(800); JsonPrimitive("late") }
        processes += pkg
        val l = link(a.opener(), helloTimeoutMs = 400)
        l.connect()
        val busy = assertFailsWith<AppBusyException> { l.call("slow", timeoutMs = 150) }
        assertTrue(busy.message!!.contains("still running"), busy.message)
        assertEquals(LinkState.RUNNING, l.status.state, "a new connection got hello: the app is alive")
        assertEquals("empty", (l.call("echo").result as JsonPrimitive).content, "and it is called again at once")
    }

    @Test
    fun `a paused link is tried again while a screen is shown and running again when the app answers`() {
        val a = app()
        a.registry.register("hang") { Thread.sleep(1_500); JsonPrimitive("late") }
        processes += pkg
        val l = link(a.opener())
        l.connect()
        l.screenShown()
        a.answers = false
        assertFailsWith<NotRunningException> { l.call("hang", timeoutMs = 150) }
        assertEquals(LinkState.PAUSED, l.status.state)
        assertTrue(clock.pending.isNotEmpty(), "a retry is queued while the screen is shown")
        a.resume()
        awaitRunning(l)
        assertEquals(LinkState.RUNNING, l.status.state)
        assertEquals("empty", (l.call("echo").result as JsonPrimitive).content)
    }

    @Test
    fun `an app Android froze is paused as soon as a screen is shown, before any call, and nothing is sent to it`() {
        val a = app()
        processes += pkg
        val recorded = RecordedRun.empty()
        val l = link(a.opener(), recorded = { recorded })
        l.screenShown()
        assertEquals(LinkState.RUNNING, l.status.state)
        l.screenHidden()
        frozen = true
        l.screenShown()
        assertEquals(LinkState.PAUSED, l.status.state)
        assertSame(recorded, l.recordedRun())
        assertEquals(1, a.hellos.size)
        frozen = false
        clock.advance(5_000)
        assertEquals(LinkState.RUNNING, l.status.state)
        assertEquals("empty", (l.call("echo").result as JsonPrimitive).content)
    }

    @Test
    fun `an app frozen while a screen is shown is found paused without a call`() {
        val a = app()
        processes += pkg
        val l = link(a.opener())
        l.screenShown()
        clock.advance(5_000) // still thawed: the connection is kept
        assertEquals(1, a.hellos.size)
        frozen = true
        clock.advance(5_000)
        assertEquals(LinkState.PAUSED, l.status.state)
        l.screenHidden()
        assertTrue(clock.pending.isEmpty(), "nothing watches a screen that is not shown")
    }

    @Test
    fun `an app frozen since its hello is paused by the next call, which waits for nothing`() {
        val a = app()
        processes += pkg
        val l = link(a.opener())
        l.connect()
        frozen = true
        val started = System.nanoTime()
        assertFailsWith<NotRunningException> { l.call("echo", timeoutMs = 5_000) }
        assertEquals(LinkState.PAUSED, l.status.state)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000)
    }

    @Test
    fun `a running app is looked at again within a second and a half`() {
        val a = app()
        processes += pkg
        val l = link(a.opener())
        l.screenShown()
        assertTrue(clock.pending.single().at - clock.now <= 1_500)
    }

    @Test
    fun `an entry asked of an app that turns out frozen is answered from its files`() {
        val live = FakeNetworkApi()
        val files = FakeNetworkApi()
        live.failure = NotRunningException(LinkStatus(LinkState.PAUSED))
        files.entries = listOf(HttpEntry(id = "r1-1:1", runId = "r1-1", timeMs = 1, library = "okhttp3", method = "GET", url = "http://h/x", state = HttpState.COMPLETE))
        val api = SwitchingNetworkApi({ true }, live, files)
        assertEquals("r1-1:1", api.entry("r1-1:1").entry.id)
    }

    @Test
    fun `only the freezer's wait channel means frozen`() {
        assertTrue(frozenWaitChannel("do_freezer_trap"))
        assertTrue(frozenWaitChannel("__refrigerator\n"))
        assertTrue(!frozenWaitChannel("do_epoll_wait"))
        assertTrue(!frozenWaitChannel("0"))
    }

    @Test
    fun `a call on the main thread is refused, never made`() {
        val a = app()
        processes += pkg
        val l = link(a.opener())
        l.connect()
        onMain = { true }
        val e = assertFailsWith<IllegalStateException> { l.call("echo") }
        assertTrue(e.message!!.contains("main thread"), e.message)
        onMain = { false }
        assertEquals("empty", (l.call("echo").result as JsonPrimitive).content)
    }

    private fun waitFor(timeoutMs: Long = 3_000, condition: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition()) {
            check(System.nanoTime() < end) { "condition not met in $timeoutMs ms; state ${links.map { it.status }}" }
            Thread.sleep(10)
        }
    }
}
