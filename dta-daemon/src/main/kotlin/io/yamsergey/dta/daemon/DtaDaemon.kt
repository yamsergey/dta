package io.yamsergey.dta.daemon

import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import io.yamsergey.dta.daemon.adb.AdbExec
import io.yamsergey.dta.daemon.adb.PortForwards
import io.yamsergey.dta.daemon.connection.ForwardOps
import io.yamsergey.dta.daemon.connection.SidekickConnection
import io.yamsergey.dta.daemon.connection.SidekickConnectionManager
import io.yamsergey.dta.daemon.discovery.ConnectionKey
import io.yamsergey.dta.daemon.discovery.Device
import io.yamsergey.dta.protocol.ops.AdbInfo
import io.yamsergey.dta.protocol.ops.AppInfo
import io.yamsergey.dta.protocol.ops.AppList
import io.yamsergey.dta.protocol.ops.DeviceInfo
import io.yamsergey.dta.protocol.rpc.IdentityReport
import io.yamsergey.dta.daemon.discovery.SidekickDiscovery
import io.yamsergey.dta.daemon.layout.ForegroundDetector
import io.yamsergey.dta.daemon.layout.LayoutService
import io.yamsergey.dta.daemon.layout.UiAutomatorFallback
import io.yamsergey.dta.daemon.network.BodyOutput
import io.yamsergey.dta.daemon.network.BodyResult
import io.yamsergey.dta.daemon.network.NetworkScriptService
import io.yamsergey.dta.daemon.network.NetworkService
import io.yamsergey.dta.daemon.network.proto.BodyDecoding
import io.yamsergey.dta.daemon.network.proto.BodyMapping
import io.yamsergey.dta.daemon.network.proto.BodyMappingSpec
import io.yamsergey.dta.daemon.network.proto.SchemaInput
import io.yamsergey.dta.daemon.network.proto.SchemaRegistry
import io.yamsergey.dta.daemon.network.proto.SchemaSet
import io.yamsergey.dta.protocol.network.ScriptLogPage
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptList
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.layout.DetailLevel
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.LayoutFilter
import io.yamsergey.dta.protocol.layout.LayoutTreeParams
import io.yamsergey.dta.protocol.layout.Screen
import io.yamsergey.dta.protocol.network.ClearResult
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.NetworkEntryEvent
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Host-side entry point of the channel feature. In this feature the daemon
 * ships as a library (no server process yet); this class is the
 * production wiring of discovery + forwards + the connection manager.
 */
class DtaDaemon(
    private val runAdb: (List<String>) -> AdbExec.Result,
    /** Resolved adb binary, or null with [adbUnavailableReason] (feature 008: the daemon runs without adb). */
    private val adbPath: String?,
    requestTimeout: Duration = 10.seconds,
    /** Daemon state on the developer's machine: protobuf schemas and mappings (feature 006). */
    dataDir: java.io.File = defaultHome(),
    private val adbUnavailableReason: String? = null,
    /** This DTA as told to apps' sidekicks and in messages about them (feature 036). */
    private val selfVersion: String = "dev",
    /** Lines for the daemon's log (what it cleared, what it could not do). */
    private val log: (String) -> Unit = {},
) {
    constructor(
        adb: AdbExec = AdbExec(),
        requestTimeout: Duration = 10.seconds,
        dataDir: java.io.File = defaultHome(),
        selfVersion: String = "dev",
        log: (String) -> Unit = {},
    ) : this({ args -> adb.run(*args.toTypedArray()) }, adb.binaryPath, requestTimeout, dataDir, selfVersion = selfVersion, log = log)

    private val schemas = SchemaRegistry(dataDir)
    /** Feature 039: the user's WebSocket message format rules; every text message returned carries the envelope they read. */
    private val formats = io.yamsergey.dta.daemon.network.MessageFormats(dataDir)
    private val savedFilters = io.yamsergey.dta.daemon.network.SavedFilterStore(dataDir)
    private val flows = io.yamsergey.dta.daemon.timeline.FlowStore(dataDir)
    private val injectedTooling = io.yamsergey.dta.daemon.inject.InjectedTooling(dataDir)

    /**
     * Feature 076: the history of this run lives in a session store, encrypted with a key made here
     * and held only in memory, or on disk when "Keep on disk" is on. A session folder left by an
     * earlier run is unreadable and is removed before anything is written.
     */
    private val sessionKey = io.yamsergey.dta.daemon.store.SessionKey.generate()
    private val storageSettings = io.yamsergey.dta.daemon.network.NetworkStorageSettings(dataDir, log)
    /** History on disk opened at the start (to clear an old format): the stores use it, it is not opened again. */
    private var earlyDisk: io.yamsergey.dta.daemon.store.HostStore? = null

    init {
        io.yamsergey.dta.daemon.store.SessionStores.removeLeftover(dataDir)
        clearOldDiskHistory(dataDir)
    }

    /**
     * Feature 076 (FR-012): a history on disk of an older format is cleared when DTA starts, and the
     * log says once what went. The store opens, and closes at once: it is not used while "Keep on
     * disk" is off.
     */
    private fun clearOldDiskHistory(dataDir: java.io.File) {
        val folder = java.io.File(dataDir, "store")
        if (storageSettings.keepOnDisk || !java.io.File(folder, "dta.db").isFile) return
        try {
            earlyDisk = io.yamsergey.dta.daemon.store.HostStore(folder, home = folder.parentFile).also { old -> old.startedOver?.let(log) }
        } catch (e: io.yamsergey.dta.daemon.store.NewerStoreException) {
            log("history on disk not read: ${e.message}")
        } catch (e: Exception) {
            log("history on disk could not be opened: ${e.message}")
        }
    }

    /** The stores and the switch between them: opened on first use, one per daemon. */
    private val storageSwitchOpened = lazy {
        io.yamsergey.dta.daemon.network.StorageSwitch.start(dataDir, sessionKey, storageSettings.keepOnDisk, openedDisk = earlyDisk).also { sw ->
            sw.store.startedOver?.let(log)
        }
    }
    private val storageSwitch by storageSwitchOpened

    /** Feature 076: "Keep on disk" and what it does. */
    internal val storage: io.yamsergey.dta.daemon.network.NetworkStorage = io.yamsergey.dta.daemon.network.NetworkStorage(
        dataDir, storageSettings,
        object : io.yamsergey.dta.daemon.network.StorageSwitching {
            override val active get() = if (storageSwitchOpened.isInitialized()) storageSwitch.active else if (storageSettings.keepOnDisk) "disk" else "session"
            override suspend fun on() = storageSwitch.on()
            override suspend fun off() = storageSwitch.off()
        },
    )

    /** The host's network history (feature 011): opened on first use. */
    private val hostStoreOpened = lazy { storageSwitch.store as io.yamsergey.dta.daemon.store.HistoryStore }
    private val hostStore by hostStoreOpened

    internal fun hostStoreForTest(): io.yamsergey.dta.daemon.store.HistoryStore = hostStore

    internal fun closeStore() {
        if (storageSwitchOpened.isInitialized()) runCatching { storageSwitch.store.close() } else runCatching { earlyDisk?.close() }
    }

    /** Feature 071: why the archive was made anew when it was opened, for `daemon.status`; null when not, or not opened yet. */
    internal fun archiveStartedOver(): String? = if (hostStoreOpened.isInitialized()) hostStore.startedOver else null
    private val deviceIdentities = io.yamsergey.dta.daemon.device.DeviceIdentities { serial -> runAdb(listOf("-s", serial, "shell", "getprop")) }
    private val hostIndexes = java.util.concurrent.ConcurrentHashMap<ConnectionKey, io.yamsergey.dta.daemon.network.HostIndex>()

    /** Background work of the host store: copying bodies as soon as entries finish (011 US7). */
    private val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    private fun hostIndex(serial: String, pkg: String): io.yamsergey.dta.daemon.network.HostIndex =
        hostIndexes.computeIfAbsent(ConnectionKey(serial, pkg)) { key ->
            io.yamsergey.dta.daemon.network.HostIndex(hostStore, deviceIdentities.of(serial), pkg, decoding = { BodyDecoding(schemas.rules(pkg)) }, readEnvelope = { m, text -> formats.envelope(pkg, m.url, m.direction, text) }, wordsFingerprint = { schemas.fingerprint(pkg) }, searches = searches) {
                if (kotlinx.coroutines.currentCoroutineContext()[HeldOnly] != null) {
                    connections.held(key) ?: throw io.yamsergey.dta.daemon.connection.ConnectionLostException("${key.packageName} is not connected")
                } else {
                    connections.connect(key)
                }
            }.also { it.readInBackground(); startCopying(key, it); startIndexing(it) }
        }

    /** Marks background work: it uses the held connection only and never dials (see [startCopying]). */
    private class HeldOnly : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<HeldOnly>
    }

    /**
     * Catches up and copies bodies while the app is connected. It never opens a connection
     * itself, even when the app dies between the open-keys check and the call (HeldOnly):
     * attempts on an app that is gone would leave a failure behind that a query right after
     * the app restarts would get.
     */
    /** Feature 070 (research R5): the app's word index, written in small batches beside the feed, never ahead of it. */
    private fun startIndexing(index: io.yamsergey.dta.daemon.network.HostIndex) {
        background.launch {
            while (isActive) {
                val written = try {
                    index.indexWords()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    0
                }
                delay(if (written == 0) 1_000 else 10)
            }
        }
    }

    private fun startCopying(key: ConnectionKey, index: io.yamsergey.dta.daemon.network.HostIndex) {
        val worker = io.yamsergey.dta.daemon.network.CopyWorker(index)
        // Feature 068: the app's events of the connection held now; another connection ends the subscription.
        var watched: io.yamsergey.dta.daemon.connection.AppConnection? = null
        var listening: kotlinx.coroutines.Job? = null
        background.launch(HeldOnly()) {
            while (isActive) {
                if (key !in connections.openKeys()) {
                    delay(1_000)
                    continue
                }
                val copied = try {
                    val app = connections.held(key)
                    if (app != null && app !== watched) {
                        listening?.cancel()
                        index.connectionChanged()
                        watched = app
                        listening = background.launch(HeldOnly()) { app.events.collect { index.onAppEvent(it) } }
                    }
                    // Feature 068: subscribed, the app sends what it writes; else read pages and subscribe again.
                    if (!index.feedLive) index.openFeed()
                    worker.runOnce()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    delay(5_000)
                    continue
                }
                if (copied == 0L) delay(1_000)
            }
        }
    }
    private val packageUids = io.yamsergey.dta.daemon.discovery.PackageUids(runAdb)
    private val forwards = PortForwards(runAdb, packageUids)

    init {
        // FR-011: forwards leaked by a previous run are cleaned at startup.
        // Never fatal — no adb/no devices just means nothing to sweep.
        if (adbPath != null) runCatching { forwards.startupSweep() }
    }

    /** Re-runs the leaked-forward cleanup; returns how many were removed. */
    fun startupSweep(): Int = forwards.startupSweep()

    val discovery = SidekickDiscovery(runAdb, packageUids)

    val connections = SidekickConnectionManager(
        forwardOps = ForwardOps(
            forward = { forwards.forward(it) },
            remove = { serial, port -> forwards.remove(serial, port) },
        ),
        connector = { key, port ->
            SidekickConnection.connect(
                uri = URI("ws://127.0.0.1:$port/"),
                expectedPackage = key.packageName,
                requestTimeout = requestTimeout,
                // D-414: the manager waits [requestTimeout]; the dial itself is kept.
                helloTimeout = SidekickConnection.HELD,
                clientVersion = selfVersion,
            )
        },
        answerWithin = requestTimeout,
        probe = { connection ->
            runCatching { connection.request("ping", null, 2.seconds) }.isSuccess
        },
        frozen = { key -> discovery.listInstances(key.serial).any { it.packageName == key.packageName && it.paused } },
    )

    /** Feature 081 (FR-014): the saved filters are copied onto a connected app's device, at its connection and at every change. */
    private val filterSync = io.yamsergey.dta.daemon.network.FilterSync(
        words = { savedFilters.state(it).saved },
        openKeys = { connections.openKeys() },
        held = { connections.held(it) },
        log = log,
    )

    init {
        savedFilters.onChange = { pkg -> background.launch { filterSync.changed(pkg) } }
        background.launch {
            connections.changes.collect { e ->
                if (e.state == "connected" || e.state == "resumed") launch { filterSync.connected(ConnectionKey(e.device, e.app)) }
            }
        }
    }

    /** D-074: each app's sidekick socket as the watcher last saw it (its inode). */
    private val sidekickSockets = java.util.concurrent.ConcurrentHashMap<ConnectionKey, String>()

    /** 079: the apps Android froze, as the watcher's last look saw them. */
    private val pausedApps = java.util.concurrent.ConcurrentHashMap.newKeySet<ConnectionKey>()

    /** Keeps watched apps connected and says when that changes (feature 009, FR-017). */
    private val watcher = io.yamsergey.dta.daemon.connection.AppConnectionWatcher(
        instances = { serial ->
            discovery.listInstances(serial).map { i ->
                ConnectionKey(i.serial, i.packageName).also { k ->
                    i.socket?.let { s -> sidekickSockets[k] = s }
                    if (i.paused) pausedApps += k else pausedApps -= k
                }
            }
        },
        isPaused = { it in pausedApps },
        manager = connections,
        socketOf = { sidekickSockets[it] },
        foreground = { foregroundDetector.foregroundPackage(it) },
    )

    /** App connection state changes on [serial] (every device when null), for as long as collected. */
    fun appEvents(serial: String?): Flow<io.yamsergey.dta.protocol.ops.AppConnectionEvent> = watcher.events(serial)

    private val foregroundDetector = ForegroundDetector(runAdb)
    private val fallback = UiAutomatorFallback(runAdb)

    /**
     * Capture the layout tree for [pkg] on [serial], applying the sidekick-vs-
     * fallback decision ladder with honest labeling (contract §4). [pkg] null
     * means "whatever is foreground" (fallback only).
     */
    suspend fun layout(
        serial: String,
        pkg: String?,
        filters: LayoutFilter? = null,
        detail: DetailLevel = DetailLevel.SEMANTIC,
        frameworkFrames: Boolean = false,
        /** Feature 014: also the screen image and the windows on screen, around the tree. */
        screen: io.yamsergey.dta.daemon.layout.ScreenRequest? = null,
    ): LayoutCapture {
        // 079: a frozen app answers nothing; the fallback would capture whatever is on screen as if it were the app.
        if (pkg != null && runCatching { discovery.listInstances(serial) }.getOrNull()?.any { it.packageName == pkg && it.paused } == true) {
            throw io.yamsergey.dta.daemon.adb.AppPausedException(pkg)
        }
        val service = LayoutService(
            foregroundPackage = { foregroundDetector.foregroundPackage(it) },
            sidekickCapture = pkg?.let { p ->
                { params ->
                    val conn = connections.connect(ConnectionKey(serial, p))
                    val result = conn.request("layout_tree", params.toJson())
                    // 077 R5: the sidekick sends chains as deltas; the daemon keeps and serves full ones.
                    DtaJson.decodeFromJsonElement(LayoutCapture.serializer(), result).let { c -> c.copy(windows = c.windows.map { it.copy(root = io.yamsergey.dta.protocol.layout.ChainDelta.rebuild(it.root)) }) }
                }
            },
            uiautomatorCapture = { s ->
                val screen = screenOf(s)
                fallback.capture(s, screen.widthPx, screen.heightPx)
            },
            screenOf = { screenOf(it) },
        )
        val params = LayoutTreeParams(filters, detail, frameworkFrames)
        val capture = if (screen == null) service.capture(serial, pkg, params) else screenCapture.capture(serial, pkg, screen.output) { service.capture(serial, pkg, params) }
        // Feature 055: the latest whole capture of the app, for the shared selection.
        pkg?.let { selections.remember(serial, it, capture) }
        return capture
    }

    /** Feature 055: one layout selection per app, shared by every client (memory only). */
    private val selections = io.yamsergey.dta.daemon.layout.SelectionStore()

    suspend fun layoutSelection(serial: String, pkg: String, fresh: Boolean = false): io.yamsergey.dta.protocol.layout.LayoutSelection {
        // D-134 (055 FR-007): nobody may be watching the app (no connection event ends the selection then), so a read looks.
        if (selections.read(serial, pkg).elements.isNotEmpty() && processGone(serial, pkg)) selections.ended(serial, pkg)
        if (fresh) layout(serial, pkg, detail = DetailLevel.LAYOUT)
        return selections.read(serial, pkg)
    }

    /** True only when adb answered and no process of [pkg] runs (`pidof` exits 1 with nothing said); an adb failure is not the app ending. */
    private fun processGone(serial: String, pkg: String): Boolean {
        val r = runCatching { runAdb(listOf("-s", serial, "shell", "pidof", pkg)) }.getOrNull() ?: return false
        return r.exitCode == 1 && r.stdout.isBlank() && r.stderr.isBlank()
    }

    fun layoutSelections(serial: String, pkg: String): kotlinx.coroutines.flow.Flow<io.yamsergey.dta.protocol.layout.LayoutSelection> =
        selections.flow(serial, pkg).map { selections.read(serial, pkg) }

    /**
     * Feature 055: [elements] are the plugin's own (what the developer saw); [ids] and [at] are
     * resolved against the latest capture of the app, one is taken when there is none.
     */
    suspend fun layoutSelect(
        serial: String,
        pkg: String,
        mode: String,
        ids: List<Long> = emptyList(),
        at: String? = null,
        elements: List<io.yamsergey.dta.protocol.layout.SelectedElement> = emptyList(),
        by: String = "client",
    ): io.yamsergey.dta.protocol.layout.LayoutSelection {
        val S = io.yamsergey.dta.protocol.layout.Selections
        if (mode != "clear" && elements.isEmpty() && ids.isEmpty() && at == null) {
            throw io.yamsergey.dta.protocol.rpc.InvalidParamsException("give ids, a point (at: \"x,y\") or clear")
        }
        val resolved = if (ids.isEmpty() && at == null) emptyList() else {
            val (capture, capturedAt) = selections.latest(serial, pkg) ?: run {
                layout(serial, pkg, detail = DetailLevel.LAYOUT)
                selections.latest(serial, pkg) ?: throw io.yamsergey.dta.daemon.server.ClientException(io.yamsergey.dta.protocol.ops.ClientErrorCodes.NOT_FOUND, "no layout capture of $pkg to select from")
            }
            val time = java.time.LocalTime.ofInstant(java.time.Instant.ofEpochMilli(capturedAt), java.time.ZoneId.systemDefault()).withNano(0)
            val byId = if (ids.isEmpty()) emptyList() else S.byIds(capture, ids).let { (found, missing) ->
                if (missing.isNotEmpty()) throw io.yamsergey.dta.daemon.server.ClientException(io.yamsergey.dta.protocol.ops.ClientErrorCodes.NOT_FOUND, "no node ${missing.joinToString { "#$it" }} in the latest capture ($time)")
                found
            }
            val byPoint = at?.let { a ->
                val (x, y) = S.point(a) ?: throw io.yamsergey.dta.protocol.rpc.InvalidParamsException("at takes \"x,y\" in px; was '$a'")
                listOf(S.at(capture, x, y) ?: throw io.yamsergey.dta.daemon.server.ClientException(io.yamsergey.dta.protocol.ops.ClientErrorCodes.NOT_FOUND, "nothing at $x,$y on the latest capture ($time)"))
            } ?: emptyList()
            (byId + byPoint).map { (node, path) -> S.element(node, path, capturedAt, capture.screen, capture.source) }
        }
        return try {
            selections.change(serial, pkg, mode, elements + resolved, by)
        } catch (e: IllegalArgumentException) {
            throw io.yamsergey.dta.protocol.rpc.InvalidParamsException(e.message ?: "bad mode")
        }
    }

    private val selectionsOnEnd = background.launch {
        connections.changes.collect { e ->
            if (e.state == "ended") {
                selections.ended(e.device, e.app)
                // D-060: the copy answers for the stopped app, its last run said ended at this time.
                hostIndexes[ConnectionKey(e.device, e.app)]?.appEnded(System.currentTimeMillis())
            }
        }
    }

    private val screenCapture = io.yamsergey.dta.daemon.layout.ScreenCapture(
        dumpsys = { serial, args ->
            val r = runAdb(listOf("-s", serial, "shell", "dumpsys") + args)
            check(r.exitCode == 0) { r.stderr.trim().ifEmpty { "dumpsys ${args.joinToString(" ")} exited with ${r.exitCode}" } }
            r.stdout
        },
        screencap = { serial ->
            val adb = AdbExec(adbPath ?: error(adbUnavailableReason ?: "adb is not available"))
            val r = adb.runBytes("-s", serial, "exec-out", "screencap", "-p", timeout = 15.seconds)
            check(r.exitCode == 0 && r.stdout.isNotEmpty()) { r.stderr.trim().ifEmpty { "screencap exited with ${r.exitCode}" } }
            io.yamsergey.dta.daemon.layout.ScreenDiff.png(r.stdout)
        },
        // D-149: what each step of a screen capture cost, on the daemon's stderr, only with DTA_DEBUG=1.
        log = if (System.getenv("DTA_DEBUG") == "1") { line -> System.err.println("${java.time.Instant.now()} $line") } else null,
    )

    /** Network history of [pkg]: HTTP and WebSocket entries in one list (feature 004). */
    suspend fun network(serial: String, pkg: String, query: NetworkQuery = NetworkQuery()): NetworkPage {
        val service = networkService(serial, pkg)
        val page = savedFilters.applied(pkg, query, { service.list(it) }, { p, saved -> p.copy(saved = saved) })
        return formats.annotate(pkg, page, fullTexts(service, pkg, page.entries.filterIsInstance<io.yamsergey.dta.protocol.network.WsMessageEntry>(), query.redact))
    }

    /** Reads the device's history to this computer before an export; how many records could not be read, or null. */
    suspend fun networkCatchUp(serial: String, pkg: String, query: NetworkQuery): Long? = networkService(serial, pkg).catchUp(query)

    /**
     * Feature 041: format rules read a message's whole text, not its cut preview. Redacted
     * answers keep the preview (the whole text is not redacted); only apps with rules pay.
     */
    private suspend fun fullTexts(
        service: io.yamsergey.dta.daemon.network.NetworkService,
        pkg: String,
        messages: List<io.yamsergey.dta.protocol.network.WsMessageEntry>,
        redact: Boolean,
        fetch: Boolean = true,
        rulesToApply: Boolean = formats.list(pkg).isNotEmpty(),
    ): (io.yamsergey.dta.protocol.network.WsMessageEntry) -> String? {
        if (redact || messages.isEmpty() || !rulesToApply) return { null }
        val texts = runCatching { service.messageTexts(messages, formats::cut, fetch) }.getOrDefault(emptyMap())
        return { texts[it.id] }
    }

    /**
     * Feature 067: [network] for a live [view]: the rows it is shown are remembered, so an entry
     * that stops matching is told as left.
     */
    suspend fun network(serial: String, pkg: String, query: NetworkQuery, view: String?): NetworkPage {
        if (view == null) return network(serial, pkg, query)
        val service = networkService(serial, pkg)
        val page = savedFilters.applied(pkg, query, { service.list(it, view) }, { p, saved -> p.copy(saved = saved) })
        return formats.annotate(pkg, page, fullTexts(service, pkg, page.entries.filterIsInstance<io.yamsergey.dta.protocol.network.WsMessageEntry>(), query.redact))
    }

    suspend fun networkSearch(serial: String, pkg: String, query: NetworkQuery, view: String?): io.yamsergey.dta.protocol.network.SearchPage {
        if (view == null) return networkSearch(serial, pkg, query)
        val service = networkService(serial, pkg)
        return savedFilters.applied(pkg, query, { service.search(it, view) }, { p, saved -> p.copy(saved = saved) })
    }

    /** Feature 067: a live view's decision for one entry of a subscription (see [io.yamsergey.dta.daemon.network.HostIndex.decide]). */
    fun networkDecide(serial: String, pkg: String, view: String, query: NetworkQuery, entry: io.yamsergey.dta.protocol.network.NetworkEntry, stop: io.yamsergey.dta.protocol.network.PatternStop = io.yamsergey.dta.protocol.network.PatternStop.NONE, socketUrl: (String) -> String? = { null }) =
        hostIndex(serial, pkg).decide(view, query, entry, stop, socketUrl)

    fun networkCopied(serial: String, pkg: String): Flow<String> = hostIndex(serial, pkg).copied

    /** Feature 071 (D-079): the app's current run as this computer knows it (null: not known). */
    fun networkCurrentRun(serial: String, pkg: String): String? = hostIndex(serial, pkg).currentRun
    fun networkRunEntries(serial: String, pkg: String, runId: String): Long? = hostIndex(serial, pkg).runEntries(runId)

    /** Feature 071 (FR-004, D-079): what a live watch of [query] covers now. */
    fun networkScope(serial: String, pkg: String, query: NetworkQuery) = hostIndex(serial, pkg).scope(query)

    suspend fun networkLiveEntry(serial: String, pkg: String, id: String) = hostIndex(serial, pkg).liveEntry(id)

    fun networkViewsClosed(prefix: String) = hostIndexes.values.forEach { it.views.dropAll(prefix) }

    /** Feature 040: entries holding every search word of the query line, with where. */
    suspend fun networkSearch(serial: String, pkg: String, query: NetworkQuery): io.yamsergey.dta.protocol.network.SearchPage {
        val service = networkService(serial, pkg)
        return savedFilters.applied(pkg, query, { service.search(it) }, { p, saved -> p.copy(saved = saved) })
    }

    /** Feature 071 (research R6): where streamed searches run, apart from requests and the feed. */
    private val searches = io.yamsergey.dta.daemon.network.SearchRunner()

    /** Feature 071: masked or withheld locations a streamed answer lists before it only counts them. */
    private val MAX_LOCATIONS = 1_000

    /** Feature 071: what [networkFind] covered and how it ended. */
    class FindResult(
        val end: io.yamsergey.dta.protocol.network.FindEnd,
        val scope: io.yamsergey.dta.protocol.network.HistoryScope,
        val saved: io.yamsergey.dta.protocol.network.SavedFiltersApplied?,
        val redaction: io.yamsergey.dta.protocol.network.RedactionInfo?,
    )

    /**
     * Feature 071 (FR-006): [query]'s rows streamed as they are found: [started] once the scope is known,
     * [waitingAt] while over the concurrent limit, [send] for each batch, against [credit]. Saved filters,
     * redaction and the message formats apply as in [network]. Cancelling the caller stops it.
     */
    suspend fun networkFind(
        serial: String, pkg: String, query: NetworkQuery, limit: Int?,
        credit: io.yamsergey.dta.daemon.network.Credit,
        waitingAt: suspend (Int) -> Unit,
        started: suspend (io.yamsergey.dta.protocol.network.HistoryScope, io.yamsergey.dta.protocol.network.SavedFiltersApplied?) -> Unit,
        send: suspend (List<io.yamsergey.dta.protocol.network.FoundItem>) -> Unit,
    ): FindResult {
        val service = networkService(serial, pkg)
        var saved: io.yamsergey.dta.protocol.network.SavedFiltersApplied? = null
        val pass = savedFilters.applied(pkg, query, { q -> service.find(q, limit) to q }, { p, applied -> saved = applied; p })
        val masked = mutableListOf<io.yamsergey.dta.protocol.network.MaskedLocation>()
        val withheld = mutableListOf<String>()
        var moreMasked = 0
        var moreWithheld = 0
        val hasRules = formats.list(pkg).isNotEmpty()
        // D-049 (the find contract): `searching` with its scope once the walk has its place, after any `waiting`.
        val end = io.yamsergey.dta.daemon.network.FindPipeline.run(searches, credit, waitingAt, pass.first.walk, admitted = { started(pass.first.scope, saved) }) { items ->
            val shown = if (!query.redact) items else items.map { item ->
                service.redactItem(item).let { (r, info) ->
                    // A stream may mask in every row: the first locations are listed, the rest counted.
                    info.masked.forEach { if (masked.size < MAX_LOCATIONS) masked += it else moreMasked++ }
                    info.withheld.forEach { if (withheld.size < MAX_LOCATIONS) withheld += it else moreWithheld++ }
                    r
                }
            }
            val texts = if (hasRules) fullTexts(service, pkg, shown.mapNotNull { it.entry as? io.yamsergey.dta.protocol.network.WsMessageEntry }, query.redact, rulesToApply = true) else { _ -> null }
            send(if (hasRules) shown.map { it.copy(entry = formats.annotate(pkg, it.entry, texts)) } else shown)
        }
        val redaction = if (query.redact) io.yamsergey.dta.protocol.network.RedactionInfo(
            masked = masked + listOfNotNull(moreMasked.takeIf { it > 0 }?.let { io.yamsergey.dta.protocol.network.MaskedLocation("… and $it more", "", 0) }),
            withheld = withheld + listOfNotNull(moreWithheld.takeIf { it > 0 }?.let { "… and $it more" }),
        ) else null
        return FindResult(end, pass.first.scope, saved, redaction)
    }

    /** Feature 043: the app's saved network filters. */
    fun networkFilters(pkg: String) = savedFilters.state(pkg)
    fun networkFiltersAdd(pkg: String, words: String) = savedFilters.add(pkg, words)
    fun networkFiltersRemove(pkg: String, word: String) = savedFilters.remove(pkg, word)

    suspend fun networkEntry(serial: String, pkg: String, id: String, redact: Boolean = false): NetworkEntryDetail {
        val service = networkService(serial, pkg)
        val detail = service.entry(id, redact)
        val messages = detail.messages ?: listOfNotNull(detail.entry as? io.yamsergey.dta.protocol.network.WsMessageEntry)
        return formats.annotate(pkg, detail, fullTexts(service, pkg, messages, redact))
    }

    /**
     * One body: decoded text, or bytes to a file. Protobuf bodies a rule selects (built-in
     * OTLP, user mappings) come back as JSON with [BodyResult.decoding]; other binary bodies
     * need [BodyOutput.File].
     * With [redact] (an answer to an agent while the setting is on), bodies that cannot be redacted are withheld.
     */
    suspend fun networkBody(
        serial: String,
        pkg: String,
        id: String,
        part: BodyPart,
        output: BodyOutput = BodyOutput.Text,
        redact: Boolean = false,
    ): BodyResult {
        val body = networkService(serial, pkg).body(id, part, output, redact)
        if (part != BodyPart.MESSAGE || body.text == null) return body
        // Feature 039: a message read whole gets its envelope from the whole text (the list has the preview's).
        val entry = runCatching { networkService(serial, pkg).entry(id, redact).entry }.getOrNull()
        return formats.annotate(pkg, entry, body)
    }

    suspend fun networkClear(serial: String, pkg: String): ClearResult =
        networkService(serial, pkg).clear()

    /** Feature 066: how much history the app has on the device and on this computer. */
    suspend fun networkHistory(serial: String, pkg: String): io.yamsergey.dta.protocol.network.HistorySummary =
        networkService(serial, pkg).history()

    suspend fun networkHistorySet(serial: String, pkg: String, keepBytes: Long?, warnBytes: Long?): io.yamsergey.dta.protocol.network.HistorySettings =
        networkService(serial, pkg).setHistory(keepBytes, warnBytes)

    private val timelineServices = java.util.concurrent.ConcurrentHashMap<ConnectionKey, io.yamsergey.dta.daemon.timeline.TimelineService>()

    /** One app's timeline on the host, followed from its first use for the daemon's life (features 015/016). */
    private fun timelineService(serial: String, pkg: String): io.yamsergey.dta.daemon.timeline.TimelineService =
        timelineServices.computeIfAbsent(ConnectionKey(serial, pkg)) { key ->
            val timeline = io.yamsergey.dta.daemon.timeline.Timeline(session = "u${System.currentTimeMillis().toString(36)}${timelineServices.size}")
            io.yamsergey.dta.daemon.timeline.TimelineService(
                journal = timeline,
                windows = io.yamsergey.dta.daemon.ui.HostWindowWatch(pkg, timeline, dumpsys = {
                    val r = runAdb(listOf("-s", serial, "shell", "dumpsys", "window", "windows"))
                    check(r.exitCode == 0) { r.stderr.trim() }
                    r.stdout
                }),
                held = { connections.held(key) },
                connect = { connections.connect(key) },
                running = { discovery.listInstances(key.serial).any { it.packageName == key.packageName } },
            ).also { it.start(background) }
        }

    /** The app's timeline after [since] (a cursor, or `end`), oldest first. */
    suspend fun timelineEvents(
        serial: String,
        pkg: String,
        since: String? = null,
        sinceMs: Long? = null,
        sources: Set<String> = emptySet(),
        kinds: Set<String> = emptySet(),
        limit: Int = 100,
        ignoreSavedFilters: Boolean = false,
        spans: Boolean = false,
    ): io.yamsergey.dta.protocol.timeline.TimelinePage {
        // The page size (1..500) is bounded by the operation; a read written to a file asks for the whole range (077).
        val page = timelineService(serial, pkg).page(since, limit.coerceAtLeast(1), sinceMs, sources, kinds, spans)
        // Feature 065: only a page with network rows is judged (one walk of the network history).
        if (page.events.none { it.network != null }) return page
        return io.yamsergey.dta.daemon.timeline.TimelineJudging.page(page, judgeTimeline(serial, pkg, null, ignoreSavedFilters))
    }

    /** Feature 065: the network entries Network's saved filters hide from the timeline now (for a live view). */
    suspend fun timelineHidden(serial: String, pkg: String, ignoreSavedFilters: Boolean = false): io.yamsergey.dta.protocol.timeline.TimelineHidden {
        val service = timelineService(serial, pkg)
        service.refresh()
        return io.yamsergey.dta.daemon.timeline.TimelineJudging.hidden(service.journal.kept(), judgeTimeline(serial, pkg, null, ignoreSavedFilters))
    }

    /** Timeline events as the host takes them in; with [history] the kept ones first. */
    fun timelineWatch(
        serial: String, pkg: String, history: Boolean, sources: Set<String>, kinds: Set<String>, ignoreSavedFilters: Boolean = false,
    ): Flow<io.yamsergey.dta.daemon.timeline.TimelineWatchItem> = kotlinx.coroutines.flow.flow {
        val service = timelineService(serial, pkg)
        // Feature 065: Network's saved filters hide the same network rows here; which ones apply is said at the start and on a change.
        val judging = if (ignoreSavedFilters) null else io.yamsergey.dta.daemon.timeline.WatchJudging(
            words = { savedFilters.state(pkg).saved },
            judge = { judgeTimeline(serial, pkg, null, false) },
        )
        suspend fun send(events: List<io.yamsergey.dta.protocol.timeline.TimelineEvent>) {
            val batch = judging?.judge(events)
            (batch?.events ?: events).forEach { emit(io.yamsergey.dta.daemon.timeline.TimelineWatchItem.Event(it)) }
            batch?.saved?.let { emit(io.yamsergey.dta.daemon.timeline.TimelineWatchItem.Filters(it)) }
        }
        judging?.start()?.let { emit(io.yamsergey.dta.daemon.timeline.TimelineWatchItem.Filters(it)) }
        val first = service.page(null, 500, null, sources, kinds)
        if (history) send(first.events)
        var cursor = first.next
        // Live events are taken from the timeline by cursor, so watching never skips or repeats;
        // windows that are not the app's are sampled for as long as someone watches.
        val lease = background.launch { while (true) { service.windows?.touch(); kotlinx.coroutines.delay(30_000) } }
        try {
            kotlinx.coroutines.flow.merge(
                kotlinx.coroutines.flow.flow { service.events.collect { emit(Unit) } },
                kotlinx.coroutines.flow.flow { while (true) { kotlinx.coroutines.delay(1_000); emit(Unit) } },
            ).conflate().collect {
                val page = service.journal.page(cursor, 500, null, sources, kinds)
                send(page.events)
                cursor = page.next
            }
        } finally {
            lease.cancel()
        }
    }

    /** Feature 057: the app's screen-change signal, leased for as long as it is collected. */
    fun layoutSignal(serial: String, pkg: String) =
        io.yamsergey.dta.daemon.layout.LayoutSignalWatch(connect = { connections.connect(ConnectionKey(serial, pkg)) }).watch()

    /**
     * Feature 065: how Network's saved filters judge this app's timeline now; [typed] is the
     * Timeline's own line (a key typed there wins over a saved one, as in Network).
     */
    private suspend fun judgeTimeline(serial: String, pkg: String, typed: String?, ignore: Boolean): io.yamsergey.dta.daemon.network.Judgement =
        savedFilters.judge(pkg, typed, ignore) { networkService(serial, pkg).passing(it) }

    /**
     * The session as one sequence (feature 048): from what the timeline and the network capture already
     * hold, nothing new is asked of the app. Network's saved filters hide its network rows (065).
     */
    suspend fun timelineSequence(serial: String, pkg: String, limit: Int, q: String?, sinceMs: Long?, flow: String? = null, ignoreSavedFilters: Boolean = false, redact: Boolean = false, kinds: Set<String> = emptySet(), spans: Boolean = false): io.yamsergey.dta.protocol.timeline.SequencePage {
        // A bad line or an unknown flow is refused before anything is read.
        io.yamsergey.dta.daemon.timeline.SequenceBuilder.parse(q)
        val only = flow?.let { flows.resolve(serial, pkg, it) }
        val recorded = readRecorded(serial, pkg)
        // Decision 2026-11-22: built from the redacted events and sockets, so its rows and its query line read the masked text.
        val (events, sockets, redaction) = if (redact) io.yamsergey.dta.protocol.timeline.TimelineRedaction.sequenceInput(recorded.events, recorded.sockets)
            else Triple(recorded.events, recorded.sockets, null)
        val built = io.yamsergey.dta.daemon.timeline.SequenceBuilder().build(
            events, sockets, recorded.sources, limit, q, sinceMs, recorded.note,
            flows = flows.list(serial, pkg), only = only, flowsNote = flows.problem(serial, pkg),
            judgement = judgeTimeline(serial, pkg, q, ignoreSavedFilters), kinds = kinds, spans = spans,
        )
        // Feature 079: the network steps on the page get their query, status, time and script from their entries, read once.
        val joined = io.yamsergey.dta.daemon.timeline.SequenceJoin.join(built, redact) { ids -> networkService(serial, pkg).entriesById(ids) }
        return joined.page.copy(redaction = redaction?.let { it.copy(masked = it.masked + joined.masked) }, notRead = recorded.notRead)
    }

    private class Recorded(
        val events: List<io.yamsergey.dta.protocol.timeline.TimelineEvent>,
        val sockets: List<io.yamsergey.dta.protocol.network.NetworkEntry>,
        val sources: List<io.yamsergey.dta.protocol.timeline.SourceStatus>,
        val note: String?,
        val notRead: String?,
    ) {
        /** The newest moment anything recorded tells of; a flow's boundary goes after it. */
        val newestMs: Long?
            get() = (events.map { it.wallMs } + sockets.flatMap { listOfNotNull(it.timeMs, (it as? io.yamsergey.dta.protocol.network.WsConnectionEntry)?.closedAtMs) }).maxOrNull()
    }

    private suspend fun readRecorded(serial: String, pkg: String): Recorded {
        val service = timelineService(serial, pkg)
        service.windows?.touch()
        service.refresh()
        val events = service.journal.kept()
        val sockets = ArrayList<io.yamsergey.dta.protocol.network.NetworkEntry>()
        var note: String? = null
        val first = events.firstOrNull()?.wallMs
        if (first != null) {
            try {
                val network = networkService(serial, pkg)
                var before: String? = null
                var pages = 0
                do {
                    val page = network.list(
                        NetworkQuery(
                            filter = io.yamsergey.dta.protocol.network.NetworkFilter(
                                kinds = listOf(io.yamsergey.dta.protocol.network.EntryKind.WS_MESSAGE, io.yamsergey.dta.protocol.network.EntryKind.WS_CONNECTION),
                                sinceMs = first,
                            ),
                            limit = NetworkQuery.MAX_LIMIT,
                            before = before,
                            ignoreSavedFilters = true,
                        ),
                    )
                    sockets += page.entries
                    before = page.next
                } while (before != null && ++pages < SEQUENCE_SOCKET_PAGES)
                if (before != null) note = "only the newest ${sockets.size} socket messages are counted"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                note = "socket messages could not be read: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        return Recorded(events, sockets, service.sources(), note, service.notRead)
    }

    /** Feature 049: a flow starts after the newest row recorded; there must be an app to record it. */
    suspend fun timelineFlowStart(serial: String, pkg: String, name: String?): io.yamsergey.dta.protocol.timeline.FlowStarted {
        if (discovery.listInstances(serial).none { it.packageName == pkg }) {
            throw io.yamsergey.dta.daemon.adb.AppNotRunningException("$pkg is not running with DTA inside on $serial, so a flow cannot start")
        }
        // D-154 (049 FR-009, 056 US2-AS4): the app's timeline records nothing while it is off, so a flow has nothing to mark.
        io.yamsergey.dta.daemon.timeline.TimelineOff.require(timelineEnabled(serial, pkg, null))
        return flows.start(serial, pkg, name, readRecorded(serial, pkg).newestMs)
    }

    /** With the app gone too: a flow must end after a crash, at what was kept. */
    suspend fun timelineFlowEnd(serial: String, pkg: String) = flows.end(serial, pkg, readRecorded(serial, pkg).newestMs)

    suspend fun timelineFlowList(serial: String, pkg: String): io.yamsergey.dta.protocol.timeline.FlowList {
        val page = timelineSequence(serial, pkg, 1, null, null)
        return io.yamsergey.dta.protocol.timeline.FlowList(page.flows, page.flowsNote)
    }

    fun timelineFlowRename(serial: String, pkg: String, flow: String, name: String) = flows.rename(serial, pkg, flow, name)

    fun timelineFlowRemove(serial: String, pkg: String, flow: String) = flows.remove(serial, pkg, flow)

    /** Why [event] happened, or what it led to (feature 016). Throws [io.yamsergey.dta.daemon.timeline.CauseGraph.UnknownEvent]. */
    suspend fun timelineCauses(
        serial: String,
        pkg: String,
        event: String,
        direction: io.yamsergey.dta.protocol.timeline.ChainDirection = io.yamsergey.dta.protocol.timeline.ChainDirection.CAUSES,
        depth: Int = io.yamsergey.dta.daemon.timeline.CauseGraph.DEFAULT_DEPTH,
        inferred: Boolean = false,
        ignoreSavedFilters: Boolean = false,
    ): io.yamsergey.dta.protocol.timeline.CauseChain {
        val service = timelineService(serial, pkg)
        service.refresh()
        val events = service.journal.kept()
        val chain = causeGraph(serial, pkg, events, inferred).walk(event, direction, depth, inferred)
        if ((chain.nodes + chain.root).none { it.network != null }) return chain
        return io.yamsergey.dta.daemon.timeline.TimelineJudging.chain(chain, judgeTimeline(serial, pkg, null, ignoreSavedFilters))
    }

    /** The cause graph over [events]; with [inferred], recent response bodies are read for the text rule. */
    private suspend fun causeGraph(serial: String, pkg: String, events: List<io.yamsergey.dta.protocol.timeline.TimelineEvent>, inferred: Boolean): io.yamsergey.dta.daemon.timeline.CauseGraph {
        if (!inferred) return io.yamsergey.dta.daemon.timeline.CauseGraph(events)
        val ids = events.filter { it.kind == io.yamsergey.dta.protocol.timeline.Kinds.NETWORK_RESPONSE }
            .takeLast(io.yamsergey.dta.daemon.timeline.InferredRules.RECENT_RESPONSES)
            .mapNotNull { it.network?.entryId }.distinct()
        val bodies = ids.mapNotNull { id ->
            runCatching {
                networkService(serial, pkg).body(id, io.yamsergey.dta.protocol.network.BodyPart.RESPONSE, redact = true).text
                    ?.takeIf { it.length <= MAX_MATCHED_BODY }?.let { id to it }
            }.getOrNull()
        }.toMap()
        return io.yamsergey.dta.daemon.timeline.CauseGraph(events, io.yamsergey.dta.daemon.timeline.InferredRules(events, body = bodies::get))
    }

    /** What the app is in now: every facet, and each source's status (feature 016). */
    suspend fun stateCurrent(serial: String, pkg: String): io.yamsergey.dta.protocol.timeline.CurrentState {
        val service = timelineService(serial, pkg)
        service.refresh()
        return service.journal.facets.current(service.sources())
    }

    /** States and transitions of the app's current process, grouped by [facets] (feature 016). */
    suspend fun stateGraph(serial: String, pkg: String, facets: List<String>?, minHoldMs: Long = 0, inferred: Boolean = false): io.yamsergey.dta.protocol.timeline.StateGraph {
        val service = timelineService(serial, pkg)
        service.refresh()
        val timeline = service.journal
        val events = timeline.currentEpochEvents()
        val current = timeline.facets.snapshot()
        val causes = causeGraph(serial, pkg, events, inferred)
        val available = current.map { it.name }.toSet() + events.flatMap { e -> e.facets.map { it.name } }
        return io.yamsergey.dta.daemon.timeline.StateGrouper(
            events,
            io.yamsergey.dta.daemon.timeline.StateGrouper.initialValues(events, current),
            available,
            partial = timeline.currentEpochPartial(),
            causesOf = { causes.causesOf(it, inferred) },
            known = causes::hasKnownCause,
        ).graph(facets?.takeIf { it.isNotEmpty() }, minHoldMs)
    }

    /** The shortest observed path between two states (feature 016). */
    suspend fun statePath(serial: String, pkg: String, from: String, to: String?, facets: List<String>?): io.yamsergey.dta.protocol.timeline.StatePath =
        io.yamsergey.dta.daemon.timeline.StatePaths(stateGraph(serial, pkg, facets)).path(from, to)

    /** Live entry events; collect for as long as needed. */
    fun networkEvents(serial: String, pkg: String, onSubscribed: suspend () -> Unit = {}): Flow<NetworkEntryEvent> =
        networkService(serial, pkg).events(onSubscribed).map { e ->
            // Feature 041: the host's copy when it has one already (a live message usually is not copied yet).
            val m = e.entry as? io.yamsergey.dta.protocol.network.WsMessageEntry
            val full = if (m != null) fullTexts(networkService(serial, pkg), pkg, listOf(m), redact = false, fetch = false) else { _ -> null }
            e.copy(entry = formats.annotate(pkg, e.entry, full))
        }

    /** Feature 039: adds an app's message format rule; throws [io.yamsergey.dta.daemon.network.proto.SchemaException] naming what is wrong. */
    fun networkFormatAdd(pkg: String, spec: io.yamsergey.dta.protocol.network.FormatRuleSpec): io.yamsergey.dta.protocol.network.FormatRule = formats.add(pkg, spec)

    fun networkFormats(pkg: String): List<io.yamsergey.dta.protocol.network.FormatRule> = formats.list(pkg)

    fun networkFormatRemove(pkg: String, id: String): Boolean = formats.remove(pkg, id)

    /**
     * How [spec] reads the messages of [connection] (a ws-connection id), or of the newest
     * connection whose URL the rule's pattern matches; nothing is kept.
     */
    suspend fun networkFormatTest(serial: String, pkg: String, spec: io.yamsergey.dta.protocol.network.FormatRuleSpec, connection: String?): io.yamsergey.dta.protocol.network.FormatTestResult {
        val service = networkService(serial, pkg)
        val id = connection ?: run {
            val glob = Regex(spec.urlPattern.split('*').joinToString(".*") { Regex.escape(it) })
            val page = service.list(NetworkQuery(filter = io.yamsergey.dta.protocol.network.NetworkFilter(kinds = listOf(io.yamsergey.dta.protocol.network.EntryKind.WS_CONNECTION)), limit = NetworkQuery.MAX_LIMIT))
            page.entries.filterIsInstance<io.yamsergey.dta.protocol.network.WsConnectionEntry>().firstOrNull { glob.matches(it.url) }?.id
                ?: throw io.yamsergey.dta.daemon.network.proto.SchemaException("no WebSocket connection of the app matches ${spec.urlPattern}; give connection (a ws-connection id from network_list) or a urlPattern of a socket the app opened")
        }
        val detail = service.entry(id, false)
        val messages = detail.messages ?: throw io.yamsergey.dta.daemon.network.proto.SchemaException("$id is not a WebSocket connection; give a ws-connection id from network_list")
        return formats.test(spec, messages, fullTexts(service, pkg, messages.takeLast(io.yamsergey.dta.daemon.network.MessageFormats.LATEST), redact = false, rulesToApply = true))
    }

    /**
     * Adds (or replaces) a protobuf schema set for [pkg]: a compiled descriptor set or
     * `.proto` sources (no protoc needed). Throws [io.yamsergey.dta.daemon.network.proto.SchemaException]
     * naming the problem. Schemas and mappings persist under the daemon's data directory.
     */
    fun networkSchemaAdd(pkg: String, name: String, input: SchemaInput): SchemaSet = schemas.addSchema(pkg, name, input)

    fun networkSchemas(pkg: String): List<SchemaSet> = schemas.schemas(pkg)

    /** Removes a schema set; returns the mappings that used it, now broken. */
    fun networkSchemaRemove(pkg: String, name: String): List<BodyMapping> = schemas.removeSchema(pkg, name)

    /** Replaces one origin's schema set and derived mappings (feature 013). */
    fun networkSchemaSync(
        pkg: String,
        origin: io.yamsergey.dta.daemon.network.proto.SchemaOrigin,
        files: Map<String, String>,
        mappings: List<io.yamsergey.dta.daemon.network.proto.DerivedMapping>,
        notes: List<String> = emptyList(),
    ): io.yamsergey.dta.daemon.network.proto.SyncResult = schemas.sync(pkg, origin, files, mappings, notes)

    /** Maps a message type to bodies: URL glob, part, and optionally method (HTTP) or direction (WebSocket). */
    fun networkMappingAdd(pkg: String, mapping: BodyMappingSpec): BodyMapping = schemas.addMapping(pkg, mapping)

    /** User mappings (with `broken` when unusable), then the built-in OTLP rules. */
    fun networkMappings(pkg: String): List<BodyMapping> = schemas.mappings(pkg)

    fun networkMappingRemove(pkg: String, id: String): Boolean = schemas.removeMapping(pkg, id)

    /** Adds a network script to the app's list, or replaces the one with [id]; scripts persist until removed. */
    suspend fun networkScriptSet(serial: String, pkg: String, source: String, name: String, origin: ScriptOrigin, id: String?): ScriptInfo =
        scriptService(serial, pkg).set(source, name, origin, id)

    /** Spec 081: the app's script list at every change, while collected. */
    fun scriptChanges(serial: String, pkg: String) =
        io.yamsergey.dta.daemon.network.ScriptWatch({ connections.connect(ConnectionKey(serial, pkg)) }).watch()

    suspend fun networkScriptList(serial: String, pkg: String): ScriptList = scriptService(serial, pkg).list()

    suspend fun networkScriptStatus(serial: String, pkg: String, id: String): ScriptInfo = scriptService(serial, pkg).status(id)

    suspend fun networkScriptEnable(serial: String, pkg: String, id: String, on: Boolean): ScriptInfo = scriptService(serial, pkg).enable(id, on)

    suspend fun networkScriptRemove(serial: String, pkg: String, id: String): Boolean = scriptService(serial, pkg).remove(id)

    suspend fun networkScriptClear(serial: String, pkg: String, origin: ScriptOrigin?): Int = scriptService(serial, pkg).clear(origin)

    suspend fun networkScriptLogs(serial: String, pkg: String, since: Long = 0, id: String? = null): ScriptLogPage =
        scriptService(serial, pkg).logs(since, id)

    suspend fun networkWsPush(serial: String, pkg: String, connection: String?, text: String?, base64: String?, waitMs: Long?): io.yamsergey.dta.protocol.network.WsPushResult =
        scriptService(serial, pkg).push(connection, text, base64, waitMs)

    /** Feature 060: browser capture per app, started when the app connects or a switch changes. */
    private val webCaptures = java.util.concurrent.ConcurrentHashMap<ConnectionKey, io.yamsergey.dta.daemon.web.WebCapture>()

    suspend fun webCapture(serial: String, pkg: String, webview: Boolean?, customTabs: Boolean?) = web(serial, pkg).switch(webview, customTabs)
    suspend fun webStatus(serial: String, pkg: String) = web(serial, pkg).status()
    suspend fun webReload(serial: String, pkg: String, page: String) = web(serial, pkg).reload(page)
    suspend fun webDevtools(serial: String, pkg: String) = web(serial, pkg).devtools()

    internal fun web(serial: String, pkg: String): io.yamsergey.dta.daemon.web.WebCapture = webCaptures.computeIfAbsent(ConnectionKey(serial, pkg)) { key ->
        io.yamsergey.dta.daemon.web.WebCapture(serial, pkg, runAdb, { connections.connect(key) }, background, forwardRecord)
    }

    /** Feature 061: DevTools forwards this daemon makes, written down in its home. */
    private val forwardRecord by lazy { io.yamsergey.dta.daemon.web.ForwardRecord(java.io.File(dataDir, "web-forwards.json")) }

    /** Feature 061: forwards a daemon that crashed left behind are removed at start (only recorded ones). */
    private val forwardCleanup = background.launch {
        val record = forwardRecord
        val before = record.all()
        if (before.isEmpty()) return@launch
        val list = runCatching { runAdb(listOf("forward", "--list")).stdout }.getOrNull() ?: return@launch
        record.leftovers(list).forEach { (serial, port) -> runCatching { runAdb(listOf("-s", serial, "forward", "--remove", "tcp:$port")) } }
        // Only what was recorded before this daemon started: a capture starting meanwhile keeps its own.
        before.forEach { (serial, ports) -> ports.keys.forEach { record.remove(serial, it) } }
    }

    private val webOnConnect = background.launch {
        connections.changes.collect { e -> if (e.state == "connected") runCatching { web(e.device, e.app).start() } }
    }

    /** Feature 027: the app's stores. */
    /** Feature 056: the app's timeline switch (an older sidekick answers that it predates it). */
    suspend fun timelineEnabled(serial: String, pkg: String, on: Boolean?): io.yamsergey.dta.protocol.timeline.TimelineSwitch {
        val params = kotlinx.serialization.json.buildJsonObject { on?.let { put("on", kotlinx.serialization.json.JsonPrimitive(it)) } }
        val result = connections.connect(ConnectionKey(serial, pkg)).request("timeline_enabled", params)
        return DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.timeline.TimelineSwitch.serializer(), result)
    }

    fun data(serial: String, pkg: String) =
        io.yamsergey.dta.daemon.data.DataService(pkg, schemas) { connections.connect(ConnectionKey(serial, pkg)) }

    private fun scriptService(serial: String, pkg: String) =
        NetworkScriptService { connections.connect(ConnectionKey(serial, pkg)) }

    private fun networkService(serial: String, pkg: String) =
        NetworkService(BodyDecoding(schemas.rules(pkg)), hostIndex(serial, pkg)) { connections.connect(ConnectionKey(serial, pkg)) }

    private fun screenOf(serial: String): Screen {
        // wm size / density via adb, best-effort.
        val size = runAdb(listOf("-s", serial, "shell", "wm", "size")).stdout
        val (w, h) = Regex("""(\d+)x(\d+)""").find(size)?.destructured
            ?.let { (a, b) -> a.toInt() to b.toInt() } ?: (0 to 0)
        val density = runAdb(listOf("-s", serial, "shell", "wm", "density")).stdout
            .let { Regex("""(\d+)""").find(it)?.value?.toFloat()?.div(160f) ?: 1f }
        return Screen(w, h, density)
    }

    /**
     * Opens [uri] on the device (feature 012 US2): who received it, and — when the app with DTA
     * did — the link's record, awaited for a few seconds; for an http(s) link the app did not
     * get, its host's App Links state.
     */
    suspend fun linksOpen(serial: String, uri: String, pkg: String?, only: Boolean = false): io.yamsergey.dta.protocol.network.LinkOpenResult {
        val quoted = io.yamsergey.dta.daemon.links.LinkParsers.shellQuote(uri)
        fun linkIds(app: String): Set<String> = runCatching {
            kotlinx.coroutines.runBlocking { linkQuery(serial, app, uri) }
        }.getOrDefault(emptySet())
        val before = pkg?.let(::linkIds).orEmpty()
        val command = "am start -W -a android.intent.action.VIEW -d $quoted" + (pkg?.takeIf { only }?.let { " -p $it" } ?: "") + " --user current"
        val output = runAdb(listOf("-s", serial, "shell", command)).let { it.stdout + it.stderr }
        val result = io.yamsergey.dta.daemon.links.LinkParsers.launch(output, pkg)
        if (result.outcome == io.yamsergey.dta.protocol.network.LinkOpenOutcome.RECEIVED) {
            val app = result.packageName ?: pkg ?: return result
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline) {
                val now = runCatching { linkQuery(serial, app, uri) }.getOrDefault(emptySet())
                (now - before).firstOrNull()?.let { return result.copy(recordId = it) }
                kotlinx.coroutines.delay(300)
            }
            val why = runCatching { capabilityReport(serial, app).capabilities.firstOrNull { it.name == "links" }?.reason }.getOrNull()
            return result.copy(reason = listOfNotNull(result.reason, "received, but DTA has no record of it" + (why?.let { ": $it" } ?: " (no record arrived within 5 s)")).joinToString("; "))
        }
        val host = runCatching { java.net.URI(uri) }.getOrNull()?.takeIf { it.scheme == "http" || it.scheme == "https" }?.host
        if (host != null && pkg != null) {
            val state = runCatching { linksVerification(serial, pkg) }.getOrNull()
            return result.copy(appLinks = state?.hosts?.firstOrNull { it.host.equals(host, ignoreCase = true) } ?: io.yamsergey.dta.protocol.network.AppLinkHost(host, "not declared", "$pkg declares no App Links for $host"))
        }
        return result
    }

    private suspend fun linkQuery(serial: String, pkg: String, uri: String): Set<String> =
        network(serial, pkg, NetworkQuery(filter = io.yamsergey.dta.protocol.network.NetworkFilter(kinds = listOf(io.yamsergey.dta.protocol.network.EntryKind.LINK), url = uri), limit = 50))
            .entries.map { it.id }.toSet()

    /** `pm get-app-links` for [pkg] (feature 012 US3); unavailable before Android 12. */
    fun linksVerification(serial: String, pkg: String): io.yamsergey.dta.protocol.network.AppLinksState {
        val sdk = runAdb(listOf("-s", serial, "shell", "getprop", "ro.build.version.sdk")).stdout.trim().toIntOrNull() ?: 0
        if (sdk < 31) return io.yamsergey.dta.daemon.links.LinkParsers.appLinks("", sdk)
        val output = runAdb(listOf("-s", serial, "shell", "pm", "get-app-links", "--user", "current", pkg)).stdout
        return io.yamsergey.dta.daemon.links.LinkParsers.appLinks(output, sdk)
    }

    /** The host's network archive (feature 011, the archive-ops contract). */
    fun archiveList(): io.yamsergey.dta.protocol.network.ArchiveListing = hostStore.listing()

    /** Deletes archived history; without [confirm] says what would go. The live history is refused. */
    fun archiveDelete(target: io.yamsergey.dta.daemon.store.DeleteTarget, confirm: Boolean): io.yamsergey.dta.protocol.network.ArchiveDeletion =
        io.yamsergey.dta.protocol.network.ArchiveDeletion(confirm, hostStore.delete(target, dryRun = !confirm))
            .also { if (confirm) storage.changed() }

    suspend fun shutdown() {
        // Feature 060: held pages are released and DevTools forwards removed.
        webCaptures.values.forEach { runCatching { it.stop() } }
        background.cancel()
        connections.shutdown()
        closeStore()
    }

    // --- Feature 008: what the daemon process serves besides the per-app operations.

    fun adbInfo(): AdbInfo = AdbInfo(path = adbPath, available = adbPath != null, reason = adbUnavailableReason)

    /** Connected devices with their state; the model for online ones. */
    fun devices(): List<DeviceInfo> {
        val states = deviceStates()
        // Asked side by side and waited for a short while each: a device that answers nothing has no model and holds up nobody.
        val models = states.filter { it.state == "online" }.associate { d ->
            d.serial to java.util.concurrent.CompletableFuture.supplyAsync({
                runAdb(listOf("-s", d.serial, "shell", "getprop", "ro.product.model")).stdout.trim().ifEmpty { null }
            }, { task -> Thread(task, "dta-model-${d.serial}").apply { isDaemon = true }.start() })
        }
        val deadline = System.currentTimeMillis() + MODEL_WAIT_MS
        return states.map { d ->
            d.copy(model = models[d.serial]?.let { f -> runCatching { f.get(maxOf(0, deadline - System.currentTimeMillis()), java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull() })
        }
    }

    /** The connected devices and their state, from adb's own list: no device is asked anything. */
    fun deviceStates(): List<DeviceInfo> = discovery.listDevices().map { DeviceInfo(serial = it.serial, state = it.state.name.lowercase()) }

    /** Apps on [serial] with a running sidekick, and the foreground app. */
    fun apps(serial: String): AppList {
        val (foreground, sidecar) = foregroundDetector.foreground(serial)
        val withDta = discovery.listInstances(serial).distinctBy { it.packageName }
        // 079: an app Android froze stays listed, as paused (it is not gone, and it is not running).
        return AppList(serial, foreground, withDta.map { i ->
            // A paused app says so by its state; an old connect error belongs to the app as it was.
            AppInfo(i.packageName, i.packageName == foreground, if (i.paused) null else connections.lastError(ConnectionKey(serial, i.packageName)), if (i.paused) AppInfo.PAUSED else AppInfo.RUNNING)
        }, foregroundSidecar = sidecar,
            // 081 (D-426): asked only for an app without DTA in front; with DTA it is not a question.
            foregroundHome = foreground != null && withDta.none { it.packageName == foreground } && foregroundDetector.isHome(serial, foreground))
    }

    fun isPaused(serial: String, pkg: String): Boolean =
        runCatching { discovery.listInstances(serial) }.getOrNull()?.any { it.packageName == pkg && it.paused } == true

    fun foregroundPackage(serial: String): String? = foregroundDetector.foregroundPackage(serial)

    /** What the app's sidekick reports about its capabilities and libraries. */
    suspend fun capabilityReport(serial: String, pkg: String): IdentityReport = injectedTooling.annotate(
        DtaJson.decodeFromJsonElement(
            IdentityReport.serializer(),
            connections.connect(ConnectionKey(serial, pkg)).request("identity"),
        ),
    )

    /** Open app connections (for `daemon.status`). */
    fun openConnections(): List<ConnectionKey> = connections.openKeys()

    companion object {
        /** How long a list of devices waits for their models. */
        private const val MODEL_WAIT_MS = 5_000L

        /** Pages of 1000 read for one answer: an endless stream does not make the sequence slow. */
        private const val SEQUENCE_SOCKET_PAGES = 5
        /** Larger response bodies are not searched for a shown text (feature 016, inferred `text-match`). */
        private const val MAX_MATCHED_BODY = 64 * 1024

        /** A daemon whose device operations fail with [reason] (adb not found); everything else works. */
        fun withoutAdb(reason: String, dataDir: java.io.File, log: (String) -> Unit = {}): DtaDaemon =
            DtaDaemon({ throw AdbUnavailableException(reason) }, null, dataDir = dataDir, adbUnavailableReason = reason, log = log)
    }
}

/** adb could not be found or run; the message says where DTA looked and how to fix it. */
class AdbUnavailableException(message: String) : Exception(message)

/** `$DTA_HOME`, else `-Ddta.home`, else `~/.dta` — as the clients resolve it. */
fun defaultHome(env: Map<String, String> = System.getenv(), property: String? = System.getProperty("dta.home")): java.io.File =
    java.io.File(env["DTA_HOME"]?.takeIf { it.isNotBlank() } ?: property?.takeIf { it.isNotBlank() } ?: (System.getProperty("user.home") + "/.dta"))
