package io.yamsergey.dta.daemon.connection

import io.yamsergey.dta.daemon.discovery.ConnectionKey
import io.yamsergey.dta.protocol.ops.AppConnectionEvent
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.HelloResult
import io.yamsergey.dta.protocol.rpc.PROTOCOL_VERSION
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** App connection state changes (feature 009, FR-017; the daemon-protocol contract). */
class AppConnectionEventsTest {

    private class Link(pkg: String) : AppConnection {
        override val hello = HelloResult(PROTOCOL_VERSION, "dta-sidekick", "0.10.0", pkg)
        override val events: SharedFlow<Event> = MutableSharedFlow()
        var open = true
        var answers = true
        override val isOpen: Boolean get() = open
        override suspend fun request(method: String, params: JsonObject?, timeout: Duration?): JsonElement {
            if (!open || !answers) throw ConnectionLostException("app disconnected")
            return JsonPrimitive("ok")
        }
        override suspend fun close() { open = false }
    }

    private class Harness {
        val links = mutableMapOf<ConnectionKey, Link>()
        var refuse: String? = null
        var now = 0L
        val manager = SidekickConnectionManager(
            forwardOps = ForwardOps(forward = { 40000 }, remove = { _, _ -> }),
            connector = { key, _ ->
                refuse?.let { throw VersionIncompatibleException(it) }
                Link(key.packageName).also { links[key] = it }
            },
            probe = { c -> runCatching { c.request("ping", null, 1.seconds) }.isSuccess },
            cooldown = 2.seconds,
            clock = { now },
        )

        /** Runs [block], then returns the events it produced. */
        suspend fun events(block: suspend () -> Unit): List<AppConnectionEvent> {
            val seen = mutableListOf<AppConnectionEvent>()
            val collector = kotlinx.coroutines.GlobalScope.async(start = CoroutineStart.UNDISPATCHED) { manager.changes.collect { seen += it } }
            block()
            kotlinx.coroutines.delay(50)
            collector.cancel()
            return seen
        }
    }

    private val key = ConnectionKey("emulator-5554", "com.example.shop")

    @Test
    fun `a watcher that comes later is told the apps already connected first`() = runBlocking {
        val h = Harness()
        h.manager.connect(key)
        // An app the watcher's own look will not find: only what is held already is told.
        val watcher = AppConnectionWatcher({ emptyList() }, h.manager, interval = 10.seconds)
        val first = withTimeout(2.seconds) { watcher.events("emulator-5554").take(1).toList() }
        assertEquals(listOf(AppConnectionEvent("emulator-5554", "com.example.shop", "connected")), first)
    }

    @Test
    fun `a new connection is connected once, reuse says nothing`() = runBlocking {
        val h = Harness()
        val events = h.events {
            h.manager.connect(key)
            h.manager.connect(key)
        }
        assertEquals(listOf(AppConnectionEvent("emulator-5554", "com.example.shop", "connected")), events)
    }

    @Test
    fun `a version mismatch is refused with the cause, once while it lasts`() = runBlocking {
        val h = Harness()
        h.refuse = "sidekick speaks protocol 2, this daemon 1 — update DTA"
        val events = h.events {
            assertFailsWith<VersionIncompatibleException> { h.manager.connect(key) }
            h.now += 5_000
            assertFailsWith<VersionIncompatibleException> { h.manager.connect(key) }
        }
        assertEquals(listOf(AppConnectionEvent("emulator-5554", "com.example.shop", "refused", "sidekick speaks protocol 2, this daemon 1 — update DTA")), events)
    }

    @Test
    fun `a link that stops answering is lost with the cause, then connected again`() = runBlocking {
        val h = Harness()
        h.manager.connect(key)
        h.links.getValue(key).answers = false
        val events = h.events { h.manager.connect(key) }
        assertEquals(listOf("lost", "connected"), events.map { it.state })
        assertTrue(events[0].reason!!.isNotBlank())
    }

    @Test
    fun `an ended process is ended once and the link released`() = runBlocking {
        val h = Harness()
        h.manager.connect(key)
        val events = h.events {
            h.manager.ended(key)
            h.manager.ended(key)
        }
        assertEquals(listOf(AppConnectionEvent("emulator-5554", "com.example.shop", "ended")), events)
        assertEquals(false, h.links.getValue(key).open)
        assertEquals(emptyList(), h.manager.openKeys())
    }

    /** D-407: said as everywhere else: it did not answer and may be stalled. */
    @Test
    fun `a lost link's cause says the app did not answer and may be stalled`() = runBlocking {
        val h = Harness()
        h.manager.connect(key)
        h.links.getValue(key).answers = false
        val events = h.events { h.manager.held(key) }
        assertEquals(listOf("the app did not answer; it may be stalled"), events.map { it.reason })
    }

    @Test
    fun `the watcher connects to apps that appear and ends those that disappear`() = runBlocking {
        val h = Harness()
        var running = listOf(key)
        val watcher = AppConnectionWatcher(instances = { serial -> running.filter { serial == null || it.serial == serial } }, manager = h.manager, interval = 20.milliseconds)
        val events = withTimeout(30.seconds) {
            val collected = async { watcher.events("emulator-5554").take(2).toList() }
            kotlinx.coroutines.delay(100)
            running = emptyList()
            collected.await()
        }
        assertEquals(listOf("connected", "ended"), events.map { it.state })
    }

    @Test
    fun `the watcher states a link lost while the app keeps running`() = runBlocking {
        val h = Harness()
        val watcher = AppConnectionWatcher(instances = { listOf(key) }, manager = h.manager, interval = 20.milliseconds)
        val events = withTimeout(30.seconds) {
            val collected = async { watcher.events(null).take(3).toList() }
            kotlinx.coroutines.delay(100)
            h.links.getValue(key).open = false
            collected.await()
        }
        assertEquals(listOf("connected", "lost", "connected"), events.map { it.state })
    }

    /**
     * D-074: the watcher connects every app with a sidekick socket, selected or not. One whose sidekick does
     * not answer is tried with the background backoff, not every cooldown.
     */
    @Test
    fun `the watcher backs off from an app whose sidekick does not answer`() = runBlocking {
        val start = System.nanoTime()
        val dials = java.util.concurrent.atomic.AtomicInteger()
        val manager = SidekickConnectionManager(
            forwardOps = ForwardOps(forward = { 40000 }, remove = { _, _ -> }),
            connector = { _, _ -> dials.incrementAndGet(); throw ConnectException("cannot reach sidekick (request timed out)") },
            probe = { true },
            cooldown = 2.seconds,
            clock = { (System.nanoTime() - start) / 10_000 }, // 100 times faster: 1.5 s here is 150 s
            log = {},
        )
        val watcher = AppConnectionWatcher(instances = { listOf(key) }, manager = manager, interval = 10.milliseconds)
        val job = launch { watcher.events(null).collect {} }
        kotlinx.coroutines.delay(1_500)
        job.cancel()
        assertTrue(dials.get() in 1..10, "150 s of polling, backed off: ${dials.get()} tries (every 2 s would be ~75)")
    }

    /**
     * D-069: the watcher dialled the apps of a round one after another. An app whose sidekick does not answer
     * (a frozen background fixture) held each round for its whole hello wait (10 s), so a freshly launched app
     * behind two or three of them was not dialled within `dta run`'s 30 s.
     */
    @Test
    fun `an app whose sidekick does not answer does not hold up the connect of another`() = runBlocking {
        val frozen = ConnectionKey("emulator-5554", "com.example.frozen")
        val fresh = ConnectionKey("emulator-5554", "com.example.fresh")
        val manager = SidekickConnectionManager(
            forwardOps = ForwardOps(forward = { 40000 }, remove = { _, _ -> }),
            connector = { k, _ ->
                if (k == frozen) { kotlinx.coroutines.delay(10_000); throw ConnectException("cannot reach sidekick (request timed out)") }
                Link(k.packageName)
            },
            probe = { true },
            log = {},
        )
        // The frozen app runs from the start; the fresh one is launched after the first look.
        val looks = java.util.concurrent.atomic.AtomicInteger()
        val watcher = AppConnectionWatcher(instances = { if (looks.getAndIncrement() == 0) listOf(frozen) else listOf(frozen, fresh) }, manager = manager, interval = 20.milliseconds)
        val connected = withTimeout(2.seconds) { watcher.events("emulator-5554").first { it.app == fresh.packageName && it.state == "connected" } }
        assertEquals("connected", connected.state)
    }

    /**
     * D-074: each watching client ran its own scan loop (adb devices + cat /proc/net/unix every second);
     * with the plugin, a CLI watch and a run that was 3 scans a second. Watchers share one scan per device.
     */
    @Test
    fun `watchers of a device share one scan, which stops with the last of them`() = runBlocking {
        val h = Harness()
        val scans = java.util.concurrent.atomic.AtomicInteger()
        val watcher = AppConnectionWatcher(instances = { scans.incrementAndGet(); listOf(key) }, manager = h.manager, interval = 50.milliseconds)
        val one = launch { watcher.events(null).collect {} }
        kotlinx.coroutines.delay(1_000)
        val alone = scans.get()
        val more = listOf(launch { watcher.events(null).collect {} }, launch { watcher.events("emulator-5554").collect {} })
        kotlinx.coroutines.delay(1_000)
        val shared = scans.get() - alone
        assertTrue(shared <= alone * 3 / 2, "3 watchers scanned $shared times in the second 1 s, one alone $alone")
        (more + one).forEach { it.cancel() }
        kotlinx.coroutines.delay(200)
        val stopped = scans.get()
        kotlinx.coroutines.delay(300)
        assertEquals(stopped, scans.get(), "no watcher: no scan")
    }

    @Test
    fun `the watcher only reports the device it watches`() = runBlocking {
        val h = Harness()
        val other = ConnectionKey("emulator-5556", "com.example.shop")
        val watcher = AppConnectionWatcher(instances = { serial -> listOf(key, other).filter { serial == null || it.serial == serial } }, manager = h.manager, interval = 20.milliseconds)
        val firstForOther = async { withTimeout(30.seconds) { watcher.events("emulator-5556").take(1).toList() } }
        // A watcher of every device connects emulator-5554 meanwhile; the first must not see it.
        // (It may first be told emulator-5556, connected before it came.)
        val forAll = async { withTimeout(30.seconds) { watcher.events(null).first { it.device == "emulator-5554" } } }
        assertEquals(listOf("emulator-5556"), firstForOther.await().map { it.device })
        assertEquals("connected", forAll.await().state)
    }

    /**
     * D-143: an app brought to the front without a new process (am start without -S, a task switch) changes no connection; the
     * daemon, which does the looking, tells the plugin which package is in front now.
     */
    @Test
    fun `a change of the package in front is told as a foreground event, the first look says nothing`() = runBlocking {
        val h = Harness()
        val front = java.util.concurrent.atomic.AtomicReference<String?>("com.example.plain")
        val watcher = AppConnectionWatcher(instances = { emptyList() }, manager = h.manager, interval = 20.milliseconds, foreground = { front.get() })
        val events = withTimeout(30.seconds) {
            val collected = async { watcher.events("emulator-5554").take(2).toList() }
            kotlinx.coroutines.delay(150)
            front.set("com.example.shop")
            kotlinx.coroutines.delay(150)
            front.set("com.android.settings")
            collected.await()
        }
        assertEquals(
            listOf(AppConnectionEvent("emulator-5554", "com.example.shop", "foreground"), AppConnectionEvent("emulator-5554", "com.android.settings", "foreground")),
            events,
        )
    }

    /** 079 US6, per fixture app: running -> frozen is `paused`, thawed is `resumed`, never `ended` / `connected` in between. */
    @Test
    fun `a frozen app is paused, not ended, and resumed when it thaws`() = runBlocking {
        for (pkg in io.yamsergey.dta.daemon.FIXTURE_PACKAGES) {
            val k = ConnectionKey("emulator-5554", pkg)
            val h = Harness()
            val frozen = java.util.concurrent.atomic.AtomicBoolean(false)
            val watcher = AppConnectionWatcher(instances = { listOf(k) }, manager = h.manager, interval = 20.milliseconds, isPaused = { frozen.get() })
            // Each step waits for what the one before said, never for a fixed time: a slow machine only makes it slower.
            val events = java.util.concurrent.CopyOnWriteArrayList<AppConnectionEvent>()
            val job = launch { watcher.events("emulator-5554").collect { events += it } }
            suspend fun until(state: String) = withTimeout(30.seconds) { while (events.none { it.state == state }) kotlinx.coroutines.delay(5) }
            until("connected"); frozen.set(true)
            until("paused"); frozen.set(false)
            until("resumed")
            job.cancel()
            assertEquals(listOf("connected", "paused", "resumed"), events.map { it.state }, pkg)
            assertEquals("frozen by Android in the background", events[1].reason, pkg)
            // `resumed` is said when the thaw is seen, before the dial: the link follows.
            withTimeout(30.seconds) { while (h.manager.openKeys().isEmpty()) kotlinx.coroutines.delay(10) }
            assertEquals(listOf(k), h.manager.openKeys(), "$pkg: dialled again after the thaw")
        }
    }

    @Test
    fun `a paused app that goes away is ended once`() = runBlocking {
        val h = Harness()
        var state = "running"
        val watcher = AppConnectionWatcher(
            instances = { if (state == "gone") emptyList() else listOf(key) },
            manager = h.manager, interval = 20.milliseconds, isPaused = { state == "paused" },
        )
        val events = java.util.concurrent.CopyOnWriteArrayList<AppConnectionEvent>()
        val job = launch { watcher.events("emulator-5554").collect { events += it } }
        suspend fun until(s: String) = withTimeout(30.seconds) { while (events.none { it.state == s }) kotlinx.coroutines.delay(5) }
        until("connected"); state = "paused"
        until("paused"); state = "gone"
        until("ended")
        job.cancel()
        assertEquals(listOf("connected", "paused", "ended"), events.map { it.state })
        assertEquals(emptyList(), h.manager.openKeys())
    }

    @Test
    fun `a paused key is never dialled, and one frozen from the first look is not announced again (the snapshot says it)`() = runBlocking {
        val dials = java.util.concurrent.atomic.AtomicInteger()
        val manager = SidekickConnectionManager(
            forwardOps = ForwardOps(forward = { 40000 }, remove = { _, _ -> }),
            connector = { k, _ -> dials.incrementAndGet(); Link(k.packageName) },
            probe = { true },
            log = {},
        )
        val frozen = java.util.concurrent.atomic.AtomicBoolean(true)
        val watcher = AppConnectionWatcher(instances = { listOf(key) }, manager = manager, interval = 20.milliseconds, isPaused = { frozen.get() })
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        val job = launch { watcher.events("emulator-5554").collect { seen += it.state } }
        kotlinx.coroutines.delay(300)
        assertEquals(emptyList(), seen.toList(), "frozen from the first look: no event, the list says it")
        assertEquals(0, dials.get(), "a frozen app is never dialled")
        frozen.set(false)
        withTimeout(30.seconds) { while ("resumed" !in seen) kotlinx.coroutines.delay(20) }
        assertEquals(listOf("resumed"), seen.toList())
        job.cancel()
    }

    /** D1: per transition only the app that changed is told, `paused` once on the freeze, `resumed` once on the thaw. */
    @Test
    fun `only the app that changed is told, others already paused say nothing`() = runBlocking {
        val h = Harness()
        val keys = io.yamsergey.dta.daemon.FIXTURE_PACKAGES.map { ConnectionKey("emulator-5554", it) }
        val frozen = java.util.concurrent.ConcurrentHashMap.newKeySet<ConnectionKey>().apply { addAll(keys.drop(1)) }
        val watcher = AppConnectionWatcher(instances = { keys }, manager = h.manager, interval = 20.milliseconds, isPaused = { it in frozen })
        val seen = java.util.concurrent.CopyOnWriteArrayList<AppConnectionEvent>()
        val job = launch { watcher.events("emulator-5554").collect { seen += it } }
        // The first look is done when the one running app has been told connected (the others are frozen from it, silently): the event, not
        // the open link, which is stored a moment before it is said.
        withTimeout(30.seconds) { while (seen.none { it.state == "connected" && it.app == keys[0].packageName }) kotlinx.coroutines.delay(5) }
        seen.clear()
        frozen += keys[0]
        withTimeout(30.seconds) { while (seen.none { it.state == "paused" }) kotlinx.coroutines.delay(20) }
        kotlinx.coroutines.delay(200)
        assertEquals(listOf(keys[0].packageName to "paused"), seen.map { it.app to it.state })
        seen.clear()
        frozen -= keys[0]
        withTimeout(30.seconds) { while (seen.none { it.state == "resumed" }) kotlinx.coroutines.delay(20) }
        kotlinx.coroutines.delay(200)
        assertEquals(listOf(keys[0].packageName to "resumed"), seen.map { it.app to it.state })
        job.cancel()
    }

    @Test
    fun `resumed is told before the foreground line of the same look`() = runBlocking {
        val h = Harness()
        // One world, read once per look: a look never sees the thaw without the foreground change (or the reverse), as the device scan does not.
        val world = java.util.concurrent.atomic.AtomicReference(true to "com.example.other")
        val look = java.util.concurrent.atomic.AtomicReference(world.get())
        val looks = java.util.concurrent.atomic.AtomicInteger()
        val watcher = AppConnectionWatcher(instances = { looks.incrementAndGet(); look.set(world.get()); listOf(key) }, manager = h.manager, interval = 20.milliseconds, isPaused = { look.get().first }, foreground = { look.get().second })
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        val job = launch { watcher.events("emulator-5554").collect { seen += it.state } }
        // Two looks done: the frozen app and the front package were seen once, silently.
        withTimeout(30.seconds) { while (looks.get() < 2) kotlinx.coroutines.delay(5) }
        world.set(false to key.packageName)
        withTimeout(30.seconds) { while ("foreground" !in seen) kotlinx.coroutines.delay(20) }
        job.cancel()
        assertEquals(listOf("resumed", "foreground"), seen.toList().filter { it == "resumed" || it == "foreground" })
    }

    /** D1: a link that broke because Android froze the app is `paused`, never `lost` (the freeze is checked before saying lost). */
    @Test
    fun `a link broken by a freeze is paused, not lost`() = runBlocking {
        val frozen = java.util.concurrent.atomic.AtomicBoolean(false)
        val link = java.util.concurrent.atomic.AtomicReference<Link>()
        val manager = SidekickConnectionManager(
            forwardOps = ForwardOps(forward = { 40000 }, remove = { _, _ -> }),
            connector = { k, _ -> Link(k.packageName).also { link.set(it) } },
            probe = { c -> runCatching { c.request("ping", null, 1.seconds) }.isSuccess },
            log = {},
            frozen = { frozen.get() },
        )
        manager.connect(key)
        val seen = mutableListOf<AppConnectionEvent>()
        val collector = kotlinx.coroutines.GlobalScope.async(start = CoroutineStart.UNDISPATCHED) { manager.changes.collect { seen += it } }
        frozen.set(true); link.get().answers = false
        assertFailsWith<io.yamsergey.dta.daemon.adb.AppPausedException> { manager.connect(key) }
        frozen.set(false)
        manager.connect(key)
        // and held() on a link that stops answering while frozen
        frozen.set(true); link.get().answers = false
        assertEquals(null, manager.held(key))
        kotlinx.coroutines.delay(50)
        collector.cancel()
        assertEquals(listOf("paused", "resumed", "paused"), seen.map { it.state })
    }

    /** A later watcher gets the paused apps from the apps list it reads first, not as events. */
    @Test
    fun `a watcher that comes later is not replayed paused apps`() = runBlocking {
        val h = Harness()
        h.manager.connect(key)
        h.manager.paused(key)
        val watcher = AppConnectionWatcher({ emptyList() }, h.manager, interval = 10.seconds)
        val seen = mutableListOf<String>()
        val job = launch { watcher.events("emulator-5554").collect { seen += it.state } }
        kotlinx.coroutines.delay(200)
        job.cancel()
        assertEquals(emptyList(), seen)
    }

    /** P3: one ordered stream: a `resumed` of one app and the `foreground` of another in the same look always come resumed first. */
    @Test
    fun `resumed always comes before the foreground line of the same look, across apps`() = runBlocking {
        repeat(15) { round ->
            val h = Harness()
            val a = ConnectionKey("emulator-5554", "com.example.a")
            val b = ConnectionKey("emulator-5554", "com.example.b")
            val world = java.util.concurrent.atomic.AtomicReference(true to "com.example.a")
            val look = java.util.concurrent.atomic.AtomicReference(world.get())
            val looks = java.util.concurrent.atomic.AtomicInteger()
            val watcher = AppConnectionWatcher(instances = { looks.incrementAndGet(); look.set(world.get()); listOf(a, b) }, manager = h.manager, interval = 10.milliseconds, isPaused = { it == a && look.get().first }, foreground = { look.get().second })
            val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
            val job = launch { watcher.events("emulator-5554").collect { if (it.state == "resumed" || it.state == "foreground") seen += it.state } }
            withTimeout(30.seconds) { while (looks.get() < 2) kotlinx.coroutines.delay(5) }
            world.set(false to "com.example.b")
            withTimeout(30.seconds) { while (seen.size < 2) kotlinx.coroutines.delay(5) }
            job.cancel()
            assertEquals(listOf("resumed", "foreground"), seen.toList(), "round $round")
        }
    }
}
