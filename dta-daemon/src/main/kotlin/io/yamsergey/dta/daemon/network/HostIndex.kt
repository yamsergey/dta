package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.connection.isStall
import io.yamsergey.dta.daemon.connection.AppConnection
import io.yamsergey.dta.daemon.connection.ConnectionLostException
import io.yamsergey.dta.daemon.connection.RequestTimeoutException
import io.yamsergey.dta.daemon.connection.SidekickRpcException
import io.yamsergey.dta.daemon.store.ArchivingStoppedException
import io.yamsergey.dta.daemon.store.PartialMovedException
import io.yamsergey.dta.daemon.store.DeviceIdentity
import io.yamsergey.dta.daemon.store.Epoch
import io.yamsergey.dta.daemon.store.HostStore
import io.yamsergey.dta.daemon.store.InstallationInfo
import io.yamsergey.dta.protocol.network.BodyCodec
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.BodyRangeResult
import io.yamsergey.dta.protocol.network.EpochCloseReason
import io.yamsergey.dta.protocol.network.HistoryContext
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsState
import io.yamsergey.dta.protocol.network.JournalIdentityResult
import io.yamsergey.dta.protocol.network.JournalPageResult
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.NetworkFilterEval
import io.yamsergey.dta.protocol.network.NetworkHistoryView
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.IdentityReport
import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.protocol.network.NetworkFilter
import io.yamsergey.dta.protocol.network.SearchPage
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import kotlinx.coroutines.async
import io.yamsergey.dta.daemon.store.StoreEntrySource
import io.yamsergey.dta.protocol.network.EntrySourceProvider
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * One app's network history on the host (feature 011 US2): caught up from the app's journal
 * before every answer, kept in the [HostStore] (the live epoch) and decoded in memory, and
 * answered with the same [NetworkHistoryView] the app would use — so the answers are the app's.
 * An app without storage answers itself, as before (memory-only fallback, FR-011).
 */
class HostIndex(
    private val store: io.yamsergey.dta.daemon.store.HistoryStore,
    private val device: DeviceIdentity,
    private val packageName: String,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The app's protobuf decoding (its schemas and mappings), for search in decoded bodies (US6). */
    private val decoding: () -> io.yamsergey.dta.daemon.network.proto.BodyDecoding = { io.yamsergey.dta.daemon.network.proto.BodyDecoding.NONE },
    /** Feature 051: a text message's envelope by the app's format rules, for `type:` and `topic:`. */
    private val readEnvelope: (io.yamsergey.dta.protocol.network.WsMessageEntry, String) -> io.yamsergey.dta.protocol.network.Envelope? =
        { _, text -> io.yamsergey.dta.protocol.network.WsFormats.detect(text) },
    /** Feature 070: names the app's schemas now; decoded bodies' words are written again when it changes. */
    private val wordsFingerprint: () -> String = { "" },
    /** Feature 071 (research R6): where answers that read bodies walk, apart from the other work; null: on the caller. */
    private val searches: SearchRunner? = null,
    private val connection: suspend () -> AppConnection,
) {
    /** Feature 070 (research R5): the app's word index, written in the background ([indexWords]). */
    private val words = WordIndexer(store, device.key, packageName, ::wordEpochs, wordsFingerprint, ::indexText)

    /** Every epoch of the app, archived and live: what the indexer writes words for. */
    private fun wordEpochs(): List<String> =
        store.epochs(device.key, packageName, io.yamsergey.dta.protocol.network.ArchiveScope(all = true)).map { it.id } +
            listOfNotNull(store.liveEpoch(device.key, packageName)?.id)

    /** An entry's words as the answers read it: bodies held here, binary ones as the app's schemas decode them. */
    private fun indexText(epochId: String, entry: NetworkEntry): io.yamsergey.dta.protocol.network.IndexText.Result =
        io.yamsergey.dta.protocol.network.IndexText.of(
            entry, { e, p -> hostBodyBytes(epochId, e, p) },
            { e, p -> decodedJson(e, p, epochId) { id -> store.entry(epochId, id) ?: store.epochOf(wordEpochs(), id)?.let { store.entry(it, id) } } },
        )

    /** Feature 070: writes one batch of pending words; how many were written (0: none waits). */
    fun indexWords(): Int = words.step()

    /** Feature 070: entries whose words are not written yet. */
    fun wordsPending(): Int = words.pending()

    /** Journal records per request, and requests per answer before the rest is left to the next one. */
    var pageSize = 500
    var catchUpBudgetPages = 40

    /**
     * An answer reads this many records left behind itself, so that it is whole (a list after a start gave 167 of
     * 250 requests); more than that and it answers at once with what it has, saying how far behind it is.
     */
    var shortBacklogRecords = SHORT_BACKLOG_RECORDS

    /**
     * Set once the feed reads the journal in the background ([openFeed]): from then on a query reads
     * one page at most before it answers, saying how far behind, instead of catching up itself
     * (found in the robot IDE, 070: a search waited ~15 s while 600k entries were caught up).
     */
    @Volatile
    private var readsInBackground = false

    /** The daemon reads this app's journal in the background from the start: a query never waits for a whole catch-up. */
    fun readInBackground() { readsInBackground = true }

    /** True while [openFeed] reads pages: a query then reads none, the catch-up beside it brings them. */
    @Volatile
    private var catchingUpInBackground = false

    private fun queryPages(): Int = when {
        catchingUpInBackground -> 0
        readsInBackground -> 1
        else -> catchUpBudgetPages
    }

    /** Feature 068: records still to read while a catch-up runs (read without the mutex by [history]). */
    @Volatile
    private var catchingUpNow = 0L
    /** Records the device said were left after the last page read. */
    private var behindNow = 0L

    /** Feature 068: (when, how far behind) of each batch applied in the last [LAG_WINDOW_MS]. */
    private val feedLags = java.util.concurrent.ConcurrentLinkedDeque<Pair<Long, Long>>()

    /** The most any batch of the last [LAG_WINDOW_MS] was behind the app, or null when none came. */
    private fun feedLag(): Long? {
        val since = clock() - LAG_WINDOW_MS
        while (feedLags.peekFirst()?.let { it.first < since } == true) feedLags.pollFirst()
        return feedLags.filter { it.first >= since }.maxOfOrNull { it.second }
    }
    /**
     * How long an answer copies the bodies it reads before it is given: the rest is read by its
     * preview and counted (coverage.bodiesPending), and the copy worker goes on. A large backlog
     * would otherwise hold the first search for minutes.
     */
    var searchCopyMs = SEARCH_COPY_MS

    private val mutex = Mutex()
    /** Feature 068: catch-ups an answer started and did not wait for. */
    private val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    @Volatile private var epochHeld: Epoch? = null

    /**
     * The live epoch. When "Keep on disk" was turned off its epoch on disk was closed and a session epoch
     * continues it (feature 076): the next read takes that one, and what was read of the old one is dropped.
     */
    private var epoch: Epoch?
        get() {
            val held = epochHeld ?: return null
            val next = store.successorOf(held.id) ?: return held
            epochHeld = next
            resetLive()
            return next
        }
        set(value) { epochHeld = value }
    @Volatile private var context: HistoryContext? = null
    private var lag = 0L
    /** Entries the device cleared that the host never read, known when the clear went through the daemon. */
    private var neverReceived = 0
    /** Feature 066: entries the device holds (its identity), when the last acknowledgement went, why none goes. */
    private var deviceEntries = 0
    private var lastAckMs: Long? = null
    private var archiveHeld: String? = null

    /**
     * Feature 069 (research R1): the live epoch as one answer reads it, from disk (each answer opens
     * one read); feature 070: narrowed by the query's filter and its words' need.
     */
    private fun liveView(epochId: String?, ctx: HistoryContext, run: io.yamsergey.dta.daemon.store.RunBound? = null, stop: io.yamsergey.dta.protocol.network.PatternStop = io.yamsergey.dta.protocol.network.PatternStop.NONE) = NetworkHistoryView.over(
        store.sources({ listOfNotNull(epochId) }, { run }), { ctx },
        { e, p -> hostBodyBytes(epochId, e, p) }, { entry, part -> decodedJson(entry, part, epochId) { socketOf(epochId, it) } }, readEnvelope, { stop },
        bodyGone = { e, p -> bodyGone(epochId, e, p) },
    )

    /** Feature 071: the app's current run of [epochId] as the default scope reads it (nothing while none was recorded). */
    private fun runBound(epochId: String?, ctx: HistoryContext): io.yamsergey.dta.daemon.store.RunBound? = epochId?.let { e ->
        val first = store.runs(e).firstOrNull { it.runId == ctx.runId }?.firstSeq ?: Long.MAX_VALUE
        io.yamsergey.dta.daemon.store.RunBound(e, ctx.runId, first)
    }

    /** Feature 071: the archived epochs (in the order they were opened) and then the live one. */
    private fun wholeIds(epochId: String?): List<String> =
        store.epochs(device.key, packageName, io.yamsergey.dta.protocol.network.ArchiveScope(all = true)).map { it.id } + listOfNotNull(epochId)

    /** Feature 071 (FR-002): the whole history this computer keeps for the app, with the live context. */
    private fun wholeView(epochId: String?, ctx: HistoryContext, stop: io.yamsergey.dta.protocol.network.PatternStop = io.yamsergey.dta.protocol.network.PatternStop.NONE): NetworkHistoryView {
        val ids = wholeIds(epochId)
        fun epochOf(e: NetworkEntry): String? = if (epochId != null && store.entry(epochId, e.id) != null) epochId else store.epochOf(ids, e.id)
        fun byId(id: String): NetworkEntry? = socketOf(epochId, id) ?: store.epochOf(ids, id)?.let { store.entry(it, id) }
        return NetworkHistoryView.over(
            store.sources({ ids }), { ctx },
            { e, p -> if (NetworkHistoryView.bodyOf(e, p)?.wholeText() != null) hostBodyBytes(null, e, p) else hostBodyBytes(epochOf(e), e, p) },
            { entry, part -> decodedJson(entry, part, epochOf(entry), ::byId) },
            readEnvelope, { stop }, bodyGone = { e, p -> bodyGone(epochOf(e), e, p) },
        )
    }

    /** Feature 071: the view of [query]'s scope over the live history: its current run, or (switch on) everything. */
    private fun scopedView(query: NetworkQuery, epochId: String?, ctx: HistoryContext, stop: io.yamsergey.dta.protocol.network.PatternStop = io.yamsergey.dta.protocol.network.PatternStop.NONE): NetworkHistoryView =
        if (query.archive) wholeView(epochId, ctx, stop) else liveView(epochId, ctx, runBound(epochId, ctx), stop)

    /** Feature 071 (FR-004, FR-014): what an answer of [query] covers, from kept counters. */
    private fun scopeOf(query: NetworkQuery, epochId: String?, ctx: HistoryContext, stopped: Boolean = false): io.yamsergey.dta.protocol.network.HistoryScope {
        val runs = epochId?.let { store.runs(it) }.orEmpty()
        val told = ctx.coverage.runs.associateBy { it.runId }
        fun shown(runId: String, entries: Long, firstMs: Long?) = told[runId].let { r ->
            io.yamsergey.dta.protocol.network.ScopeRun(runId, entries, r?.startedAtMs ?: firstMs, r?.endedAtMs, r?.ended)
        }
        val runsShown = runs.map { shown(it.runId, (it.entries - it.links).toLong(), it.firstMs) }
        // D-060: the run whose process ended (seen here, or the app not running now) says so; when, if this daemon saw it.
        val ended = endedRun
        val current = (runsShown.firstOrNull { it.runId == ctx.runId } ?: ctx.runId.takeIf { it.isNotEmpty() }?.let { shown(it, 0, null) })?.let { c ->
            when {
                c.ended != null -> c
                // D-310 (071 data-model): the end of a run is the time of its last record, as the app itself gives it once it runs again;
                // not the moment this computer saw the process go. A run with no record has no end time.
                ended?.first == c.runId -> c.copy(ended = io.yamsergey.dta.protocol.network.RunEnd.PROCESS_ENDED, endedMs = lastRecordOf(epochId, c.runId))
                stopped -> c.copy(ended = io.yamsergey.dta.protocol.network.RunEnd.PROCESS_ENDED, endedMs = lastRecordOf(epochId, c.runId))
                else -> c
            }
        }
        val startedNow = current?.startedMs
        val previous = runsShown.firstOrNull { it.runId != ctx.runId && (startedNow == null || (it.startedMs ?: 0) <= startedNow) }
        val archived = store.epochs(device.key, packageName, io.yamsergey.dta.protocol.network.ArchiveScope(all = true))
            .let { epochs ->
                // 081 (D-431): an epoch whose records a newer one holds too (Keep on disk turned) adds nothing to the count.
                val own = if (epochs.isEmpty()) emptyMap() else store.entriesHeldOnce(device.key, packageName)
                epochs.map { io.yamsergey.dta.protocol.network.ScopeEpoch(it.id, minOf(store.networkCount(it.id).toLong(), own[it.id] ?: Long.MAX_VALUE), it.closedMs, it.reason) }
            }
        val all = (epochId?.let { store.networkCount(it) } ?: 0) + archived.sumOf { it.entries }
        return if (query.archive) {
            io.yamsergey.dta.protocol.network.HistoryScope(true, all, current, previous = previous, runs = runsShown.ifEmpty { null }, epochs = archived.asReversed().ifEmpty { null })
        } else {
            val mine = current?.entries ?: 0
            io.yamsergey.dta.protocol.network.HistoryScope(false, mine, current, previous = previous, outside = (all - mine).takeIf { it > 0 }, runAllIgnored = query.runAllIgnored())
        }
    }

    /** D-310: the last record's time of an ended run; the run no longer grows unless its records are still being copied here. */
    private class LastOfEnded(val epochId: String, val runId: String, val entries: Int, val ms: Long?)
    @Volatile private var lastOfEnded: LastOfEnded? = null
    private fun lastRecordOf(epochId: String?, runId: String): Long? {
        if (epochId == null) return null
        // Kept for the epoch's kept entry count: a record copied later (or a delete) changes it, and the time (or its absence) is read again.
        val entries = store.entryCount(epochId)
        lastOfEnded?.takeIf { it.epochId == epochId && it.runId == runId && it.entries == entries }?.let { return it.ms }
        return store.runLastMs(epochId, runId).also { lastOfEnded = LastOfEnded(epochId, runId, entries, it) }
    }

    /** Feature 071: entries of the whole history that are archived, marked with their epoch (011 FR-016). */
    private fun marks(ids: Collection<String>): Map<String, io.yamsergey.dta.protocol.network.ArchivedMark>? {
        if (ids.isEmpty()) return null
        val archived = store.epochs(device.key, packageName, io.yamsergey.dta.protocol.network.ArchiveScope(all = true))
        if (archived.isEmpty()) return null
        val byId = archived.associateBy { it.id }
        val live = epoch?.id
        return ids.mapNotNull { id -> if (live != null && store.entry(live, id) != null) null else store.epochOf(archived.map { it.id }, id)?.let { id to mark(byId.getValue(it)) } }.toMap().ifEmpty { null }
    }

    /** A socket of the live epoch: kept once seen (few per run), else read from disk. */
    private fun socketOf(epochId: String?, id: String): WsConnectionEntry? = liveSockets[id]
        ?: (epochId?.let { store.entry(it, id) } as? WsConnectionEntry)?.also { liveSockets.putIfAbsent(id, it) }

    private fun emptyContext() = HistoryContext("", io.yamsergey.dta.protocol.network.Coverage(searched = 0, stored = 0, persisted = true),
        io.yamsergey.dta.protocol.rpc.CapabilityStatus(NetworkHistoryView.CAPABILITY, io.yamsergey.dta.protocol.rpc.CapabilityStatus.Status.AVAILABLE))

    /**
     * Feature 067: bodies of finished live entries not copied yet, kept as records arrive and copies
     * finish (it was one store lookup per entry and part on every answer). Copies run outside the mutex.
     */
    /** Feature 067: an entry whose body was just copied here — a live view decides it again (it was decided by its preview). */
    val copied = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1024, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)

    /** Bodies being copied now: an answer and the copy worker never append to one partial file at once. */
    private val copying = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, BodyPart>>()

    /** Feature 067: bumped whenever live entries are dropped (a new epoch, a rollback). */
    var removals = 0L
        private set

    /** Feature 067: socket connections of the live history, read by live decisions outside the mutex. */
    private val liveSockets = java.util.concurrent.ConcurrentHashMap<String, WsConnectionEntry>()

    /** Feature 067: what each live view (a plugin tab, a CLI watch) was shown. */
    internal val views = LiveViews()

    /**
     * Feature 067: a different query of a view abandons its running pass. 070: the same query (its
     * next page, a relist) does not: each of them abandoned the other's pass, and the tab said so.
     */
    private val viewQueries = java.util.concurrent.ConcurrentHashMap<String, NetworkQuery>()

    /** D-128: what this index holds per entry or per request in memory (live sockets, bodies being copied, live views): tests check it does not follow the archive's size. */
    internal fun heldInMemory(): Int = liveSockets.size + copying.size + viewQueries.size

    private fun stopperFor(view: String, query: NetworkQuery): () -> Unit {
        val mine = views.key(query)
        viewQueries[view] = mine
        return { if (viewQueries[view] != mine) throw SupersededException(view) }
    }

    /** A view's pass replaced by a newer query of the same view; the answer is not needed any more. */
    class SupersededException(view: String) : kotlinx.coroutines.CancellationException("superseded by a newer query of view $view")

    /** Feature 067: the list for a live [view]; what it shows is remembered for its live decisions. */
    suspend fun list(query: NetworkQuery, view: String): NetworkPage {
        val stop = stopperFor(view, query)
        return list(query) { v -> v.list(query, stop = stop).also { page -> views.shown(view, query, page.entries.map { it.id }) } }
    }

    /** Feature 067: the search for a live [view]. */
    suspend fun search(query: NetworkQuery, view: String): SearchPage {
        val stop = stopperFor("$view#search", query)
        return search(query) { v -> v.search(query, stop = stop) }
    }

    /**
     * Feature 067: [query]'s decision for one live entry (a subscription's event), as a pass would make it
     * now — its bodies from this computer's copy, else their previews — kept in [view]'s current match
     * set. Second: whether the entry was in that set before. Runs outside the mutex.
     */
    fun decide(view: String, query: NetworkQuery, entry: NetworkEntry, socketUrl: (String) -> String?) = decide(view, query, entry, io.yamsergey.dta.protocol.network.PatternStop.NONE, socketUrl)

    /** As [decide]; [stop] ends a decision whose pattern runs long (its subscription went away, 071). */
    fun decide(view: String, query: NetworkQuery, entry: NetworkEntry, stop: io.yamsergey.dta.protocol.network.PatternStop, socketUrl: (String) -> String?): Pair<io.yamsergey.dta.protocol.network.EntryDecision, Boolean> {
        (entry as? WsConnectionEntry)?.let { liveSockets.putIfAbsent(it.id, it) }
        val epochId = epoch?.id
        val ctx = context ?: emptyContext()
        fun socket(id: String): NetworkEntry? = socketOf(epochId, id)
            ?: socketUrl(id)?.let { WsConnectionEntry(id, entry.runId, 0, entry.library, url = it, state = WsState.OPEN) }
        val v = NetworkHistoryView({ emptyList() }, ::socket, { ctx }, { e, p -> hostBodyBytes(epochId, e, p) },
            { e, p -> decodedJson(e, p, epochId, ::socket) }, readEnvelope, { stop })
        // Feature 071: without the switch only the current run is in the view; a late update of an earlier run is not.
        // D-112: a live event carries the list form (no headers); a search term reads headers too, so it reads the entry this computer holds.
        val subject = if (query.resolved().second.isNotEmpty() && entry is io.yamsergey.dta.protocol.network.HttpEntry && entry.requestHeaders == null)
            epochId?.let { runCatching { store.entry(it, entry.id) }.getOrNull() } ?: entry else entry
        val d = if (!LiveScope.includes(query, entry, currentRun)) io.yamsergey.dta.protocol.network.EntryDecision.NO else v.decide(query, subject)
        return d to views.decided(view, query, entry.id, d.match)
    }

    /** Feature 071 (D-079): the app's current run as last told by its journal; null before it was read (or when it keeps none). */
    val currentRun: String? get() = context?.runId?.takeIf { it.isNotEmpty() }

    /** D-085: the network entries [runId] holds in the live epoch now (a scope's run.entries); null when not known. */
    fun runEntries(runId: String): Long? = epoch?.id?.let { e -> store.runs(e).firstOrNull { it.runId == runId }?.let { (it.entries - it.links).toLong() } }

    /** Feature 071 (FR-004, D-079): what [query]'s answers cover now, as a list states it; null before the journal was read. */
    fun scope(query: NetworkQuery): io.yamsergey.dta.protocol.network.HistoryScope {
        // D-079 (FR-004): before the journal is read (a fresh daemon) the scope is stated as not known yet, never left out.
        val ctx = context ?: return io.yamsergey.dta.protocol.network.HistoryScope(query.archive, 0, runNotKnownYet = true)
        return scopeOf(query, epoch?.id, ctx)
    }

    /** Feature 067: a live entry as this computer holds it now (after its body was copied). */
    suspend fun liveEntry(id: String): NetworkEntry? = epoch?.let { store.entry(it.id, id) }

    private fun resetLive() {
        liveSockets.clear()
        removals++
    }

    /**
     * After [records] went into the store ([created]: the ids that were new there): watchers are told,
     * and each finished entry's bodies are noted as still to copy (feature 069: on disk, not in
     * memory), but for one its preview holds whole: the record is its copy (070 E13).
     */
    private fun putLive(epochId: String, records: List<NetworkEntry>, created: Set<String>) {
        val told = HashSet<String>()
        for (r in records) {
            emitApplied(r, r.id in created && told.add(r.id))
            if (r is WsConnectionEntry) liveSockets[r.id] = r
            val pendingParts = ArrayList<Pair<BodyPart, Long>>()
            if (!inFlight(r)) for (part in BodyPart.entries) {
                val info = NetworkHistoryView.bodyOf(r, part) ?: continue
                // 070 E13: a body its preview holds whole (a small text message) is archived in its record: no file,
                // no hash, no rows (they held the catch-up: ~39k messages of 5 min, each written as a file).
                if (info.storedBytes <= 0 || info.wholeText() != null || store.bodyRef(epochId, r.id, part) != null) continue
                pendingParts += part to info.storedBytes
            }
            store.setPending(epochId, r.id, pendingParts)
        }
    }

    /**
     * Feature 069: a pass over [query]'s scope (071) on one read of the disk (one transaction), outside
     * the mutex. 071: one that reads bodies walks on the search pool; any pass stops when its caller is
     * cancelled, also inside a match.
     */
    private suspend fun <T> livePass(query: NetworkQuery, epochId: String?, ctx: HistoryContext, pass: (NetworkHistoryView) -> T): T {
        val runner = searches
        if (runner != null && needsBodies(query)) return runner.run { stop -> pass(scopedView(query, epochId, ctx, stop)) }
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        return pass(scopedView(query, epochId, ctx, io.yamsergey.dta.protocol.network.PatternStop { job?.isActive == false }))
    }

    suspend fun list(query: NetworkQuery): NetworkPage = list(query, pass = { v -> v.list(query) })

    /**
     * The live list through [pass] (feature 067: the whole history, or a view's candidates), run on a
     * snapshot outside the mutex; the coverage this computer adds is read under it, before.
     */
    internal suspend fun list(query: NetworkQuery, pass: (NetworkHistoryView) -> NetworkPage): NetworkPage {
        query.archiveScope?.let { asked -> return archived(query, asked).let { it.copy(scope = it.scope?.let { s -> unreadBeside(asked, s) }) } }
        // One hold of the mutex when there are no bodies to copy: beside a catch-up, each hold waits for a page.
        var snapshot: Pair<Triple<String?, HistoryContext, Long>, Extra>? = null
        var stopped: Pair<String?, HistoryContext>? = null
        var pausedNow = false
        var noRun = false
        val toCopy = mutex.withLock {
            val app = try { connection() } catch (e: Exception) { stopped = stoppedAt(e); pausedNow = e is io.yamsergey.dta.daemon.adb.AppPausedException; noRun = stopped == null && noRunToShow(query, e); if (stopped == null && !noRun) throw unread(e); null }
            if (app == null) return@withLock emptyList()
            if (!sync(app)) return appAnswers(app, query)
            (if (needsBodies(query)) pending() else emptyList()).also { if (it.isEmpty()) snapshot = liveSnapshot() }
        }
        if (noRun) return archived(query, ALL_ARCHIVE).let { it.copy(scope = it.scope?.copy(deviceNotRead = true)) }
        // D-060: the app is not running: the copy answers, its last run said ended.
        stopped?.let { (epochId, ctx) ->
            val page = livePass(query, epochId, ctx, pass)
            return page.copy(scope = copyOf(scopeOf(query, epochId, ctx, stopped = !pausedNow), epochId, pausedNow), archived = if (query.archive) marks(page.entries.map { it.id }) else page.archived)
        }
        // Copied outside the mutex: opening an entry does not wait for the bodies a search needs.
        copyAll(toCopy)
        val (at, extra) = snapshot ?: mutex.withLock { liveSnapshot() }
        val page = livePass(query, at.first, at.second, pass)
        val (earlier, elsewhere) = notHere(page.coverage.archivedOnly, extra.heldRemoved)
        return page.copy(
            scope = scopeOf(query, at.first, at.second),
            archived = if (query.archive) marks(page.entries.map { it.id }) else page.archived,
            coverage = page.coverage.copy(
                hostLagRecords = extra.hostLagRecords,
                bodiesPending = extra.bodiesPending,
                bodiesNotArchived = extra.bodiesNotArchived,
                archivedEpochs = extra.archivedEpochs.takeUnless { query.archive },
                archivingStopped = extra.archivingStopped,
                hostOnly = extra.hostOnly,
                archivedByOther = elsewhere,
                archivedByEarlierRun = earlier,
                archiveHeld = extra.archiveHeld,
            ),
        )
    }

    /**
     * D-421: of what the device removed after archiving ([removed], by computer), the entries this computer does not hold:
     * archived here by an earlier DTA run, and by other computers. The [held] ones are kept here and said as that, so they
     * are taken from this computer's own count first, then (a count the device folded, or a copy two computers made) from
     * the others': no entry is said twice.
     */
    private fun notHere(removed: Map<String, Int>?, held: Int): Pair<Int?, Int?> {
        val mine = removed?.get(store.hostId) ?: 0
        val others = (removed?.values?.sum() ?: 0) - mine
        return (mine - held).takeIf { it > 0 } to (others - (held - mine).coerceAtLeast(0)).takeIf { it > 0 }
    }

    /** Under the mutex: the live epoch and context, and the coverage this computer adds to an answer. */
    private fun liveSnapshot() = Triple(epoch?.id, context!!, removals) to Extra(
        hostLagRecords = lag.takeIf { it > 0 },
        bodiesPending = epoch?.let { store.pendingBodies(it.id).size }?.takeIf { it > 0 },
        bodiesNotArchived = epoch?.let { store.countNotArchived(it.id) }?.takeIf { it > 0 },
        archivedEpochs = store.archivedCount(device.key, packageName).takeIf { it > 0 },
        archivingStopped = store.archivingStopped,
        hostOnly = (liveCount() - deviceEntries).toLong().takeIf { lag == 0L && it > 0 },
        heldRemoved = (liveCount() - deviceEntries).coerceAtLeast(0),
        archiveHeld = archiveHeld,
    )

    private class Extra(
        val hostLagRecords: Long?, val bodiesPending: Int?, val bodiesNotArchived: Int?, val archivedEpochs: Int?,
        val archivingStopped: String?, val hostOnly: Long?, val heldRemoved: Int, val archiveHeld: String?,
    )

    /**
     * Feature 066 (the operations contract): how much history this app has on the device and on
     * this computer. The device's part is null, said why, when the app cannot be reached or is
     * too old to report it.
     */
    suspend fun history(): io.yamsergey.dta.protocol.network.HistorySummary {
        // Feature 068: while this computer catches up (the mutex held for a long read), say how far at once.
        if (mutex.isLocked) return historyMeanwhile()
        // The full answer reads the journal first; asked first after a gap, that is the whole catch-up
        // (found in the robot IDE: the plugin learned of the wait once it was over). It goes on here.
        val full = background.async { mutex.withLock { historyLocked() } }
        return kotlinx.coroutines.withTimeoutOrNull(HISTORY_WAIT_MS) { full.await() } ?: historyMeanwhile()
    }

    /** What is known without reading the journal: the device's last coverage and how far the catch-up is. */
    /** What the last full [history] found of a stalled app, and whether one is dialling it now (D-412). */
    @Volatile private var stallSaid: String? = null
    @Volatile private var dialling = false

    private fun historyMeanwhile(): io.yamsergey.dta.protocol.network.HistorySummary {
        val c = context?.coverage
        val device = if (c != null) io.yamsergey.dta.protocol.network.DeviceHistory(
            entries = deviceEntries, bytes = c.deviceBytes ?: 0, keepBytes = c.keepBytes ?: io.yamsergey.dta.protocol.network.HistoryDefaults.KEEP_BYTES,
            warnBytes = c.warnBytes ?: io.yamsergey.dta.protocol.network.HistoryDefaults.WARN_BYTES, trimHeld = c.trimHeld, lastArchivedMs = c.lastArchivedMs,
            overWarning = c.warnBytes != null && (c.deviceBytes ?: 0) > c.warnBytes!!, catchingUp = catchingUpNow.takeIf { it > 0 }, reading = c.deviceReading == true,
            feedLagMs = feedLag(),
        ) else null
        val why = stallSaid
            ?: if (dialling) "the app has not answered yet; if it is stalled, its part is read when it answers again"
            else "this computer is reading the app's history"
        return io.yamsergey.dta.protocol.network.HistorySummary(device.takeIf { stallSaid == null }, why.takeIf { device == null || stallSaid != null }, archiveHistory())
    }

    private suspend fun historyLocked(): io.yamsergey.dta.protocol.network.HistorySummary {
        var unknown: String? = null
        val deviceHistory = try {
            dialling = true
            val app = try { connection() } finally { dialling = false }
            sync(app)
            val c = context?.coverage
            if (c?.keepBytes == null || c.warnBytes == null) {
                unknown = "this app's DTA library is older and does not report its history's size; update it"
                null
            } else {
                val waiting = epoch?.let { store.waitingCount(it.id) } ?: 0
                val (earliest, latest) = epoch?.let { store.timeSpan(it.id) } ?: (null to null)
                io.yamsergey.dta.protocol.network.DeviceHistory(
                    entries = deviceEntries,
                    bytes = c.deviceBytes ?: 0,
                    earliestMs = c.earliestMs ?: earliest,
                    latestMs = latest,
                    archivedEntries = (deviceEntries - waiting).coerceAtLeast(0).takeIf { lag == 0L },
                    keepBytes = c.keepBytes!!,
                    warnBytes = c.warnBytes!!,
                    trimHeld = c.trimHeld,
                    lastArchivedMs = c.lastArchivedMs,
                    overWarning = (c.deviceBytes ?: 0) > c.warnBytes!!,
                    catchingUp = lag.takeIf { it > 0 },
                    reading = c.deviceReading == true,
                    feedLagMs = feedLag(),
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val said = e.message ?: e.javaClass.simpleName
            unknown = when {
                // D-412: a stalled or paused app runs, so it is not to be started.
                e.isStall() -> "${io.yamsergey.dta.daemon.connection.STALLED_REASON} (a debugger breakpoint, a blocked or suspended process); its part is read when it answers again"
                e is io.yamsergey.dta.daemon.adb.AppPausedException -> said
                else -> "the app is not running or cannot be reached ($said); start it to see its part"
            }
            stallSaid = unknown.takeIf { e.isStall() }
            null
        }
        return io.yamsergey.dta.protocol.network.HistorySummary(deviceHistory, unknown, archiveHistory(),
            hostOnly = (liveCount() - deviceEntries).toLong().takeIf { deviceHistory != null && lag == 0L && it > 0 })
    }

    /** This app's epochs on this device, live and archived, with their totals. */
    private fun archiveHistory(): io.yamsergey.dta.protocol.network.ArchiveHistory {
        val installations = store.listing().devices.filter { it.key == device.key }
            .flatMap { it.apps }.filter { it.packageName == packageName }.flatMap { it.installations }
        val epochs = installations.flatMap { it.epochs }
        return io.yamsergey.dta.protocol.network.ArchiveHistory(
            // 081 (D-431): copies of one record in two epochs (Keep on disk turned) are one entry held.
            entries = store.entriesHeldOnce(device.key, packageName).values.sum(),
            bytes = store.bodyBytesHeldOnce(device.key, packageName),
            earliestMs = epochs.minOfOrNull { it.openedMs },
            latestMs = epochs.maxOfOrNull { it.closedMs ?: clock() },
            installations = installations,
            startedOver = store.startedOver,
        )
    }

    /**
     * Feature 066 (research R6): before the device forgets, everything it has that this computer
     * does not is copied, within [timeoutMs]. What is still missing then is returned, with why.
     */
    suspend fun copyBeforeClear(timeoutMs: Long = CLEAR_COPY_MS): io.yamsergey.dta.protocol.network.NotKept? {
        val deadline = clock() + timeoutMs
        var why = "the copy did not finish in ${timeoutMs / 1000} s"
        try {
            mutex.withLock {
                val app = connection()
                // The whole journal before a clear, whoever else reads it.
                while (sync(app, pages = catchUpBudgetPages) && lag > 0 && clock() < deadline) Unit
            }
            // A body the copy worker (or an answer) is copying is waited for, not skipped (D-005);
            // one this copy tried and could not take stays counted.
            val tried = HashSet<Pair<String, BodyPart>>()
            while (clock() < deadline) {
                val left = pendingBodies().filter { (it.entryId to it.part) !in tried }
                if (left.isEmpty()) break
                var waiting = false
                for (body in left) {
                    if (clock() >= deadline) break
                    val key = body.entryId to body.part
                    if (key in copying) { waiting = true; continue }
                    copyBody(body.entryId, body.part)
                    tried += key
                }
                if (waiting) kotlinx.coroutines.delay(CLEAR_WAIT_MS)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            why = "the copy failed: ${e.message ?: e.javaClass.simpleName}"
        }
        return mutex.withLock {
            val bodies = pending().size
            val entries = lag.toInt()
            if (bodies == 0 && entries == 0) null else io.yamsergey.dta.protocol.network.NotKept(entries, bodies, why)
        }
    }

    /** Feature 066: tell the device now what is archived (after the copy worker copied bodies). */
    suspend fun acknowledgeNow() = mutex.withLock { runCatching { connection() }.getOrNull()?.let { acknowledge(it, force = true) } }

    /**
     * Feature 066 (research R1): what this computer has archived, so the device may remove it:
     * the cursor of the last complete catch-up, less the entries whose bodies are not copied yet.
     * None while the copy is far behind or the archive stopped, said in [archiveHeld]; at most one
     * every [ACK_EVERY_MS] unless [force]. A failure never fails the answer.
     */
    private suspend fun acknowledge(app: AppConnection, force: Boolean = false) {
        val now = clock()
        if (!force && lastAckMs?.let { now - it < ACK_EVERY_MS } == true) return
        val cursor = store.cursor(device.key, packageName) ?: return
        val position = cursor.position ?: return
        if (store.archivingStopped != null) { archiveHeld = "archive-stopped"; return }
        val keep = pending().map { it.entryId }.distinct()
        if (keep.size > MAX_KEEP) { archiveHeld = "copy-behind"; return }
        archiveHeld = null
        lastAckMs = now
        try {
            app.request(
                "network_archived",
                DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.ArchiveAck.serializer(),
                    io.yamsergey.dta.protocol.network.ArchiveAck(cursor.journalId, store.hostId, position, keep)).jsonObject,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Sent again with the next answer.
        }
    }

    /** Feature 040: the entries with search hits, over the host copy (live or archived). */
    suspend fun search(query: NetworkQuery): SearchPage = search(query) { v -> v.search(query) }

    /** The search through [pass] on a snapshot outside the mutex (feature 067). */
    internal suspend fun search(query: NetworkQuery, pass: (NetworkHistoryView) -> SearchPage): SearchPage {
        query.archiveScope?.let { scope ->
            val epochs = store.epochs(device.key, packageName, scope)
            val found = archivePass(query, epochs) { v -> v.search(query) }
            return found.copy(scope = unreadBeside(scope, explicitScope(scope, epochs)))
        }
        var at: Pair<String?, HistoryContext>? = null
        var stopped: Pair<String?, HistoryContext>? = null
        var pausedNow = false
        var noRun = false
        val toCopy = mutex.withLock {
            val app = try { connection() } catch (e: Exception) { stopped = stoppedAt(e); pausedNow = e is io.yamsergey.dta.daemon.adb.AppPausedException; noRun = stopped == null && noRunToShow(query, e); if (stopped == null && !noRun) throw unread(e); null }
            if (app == null) return@withLock emptyList()
            if (!sync(app)) {
                return SearchPage(emptyList(), degraded = listOf(DegradationMarker(NetworkHistoryView.CAPABILITY, DegradationCodes.NETWORK_SEARCH_UNAVAILABLE)))
            }
            // One hold when nothing is to copy (see [list]).
            pending().also { if (it.isEmpty()) at = epoch?.id to context!! }
        }
        if (noRun) {
            val epochs = store.epochs(device.key, packageName, ALL_ARCHIVE)
            return archivePass(query, epochs) { v -> v.search(query) }.copy(scope = explicitScope(ALL_ARCHIVE, epochs).copy(deviceNotRead = true))
        }
        // D-060: the app is not running: the copy answers, its last run said ended.
        stopped?.let { (epochId, ctx) -> return livePass(query, epochId, ctx, pass).copy(scope = copyOf(scopeOf(query, epochId, ctx, stopped = !pausedNow), epochId, pausedNow)) }
        copyAll(toCopy)
        val (epochId, ctx) = at ?: mutex.withLock { epoch?.id to context!! }
        return livePass(query, epochId, ctx, pass).copy(scope = scopeOf(query, epochId, ctx))
    }

    /**
     * Feature 071: a streamed search's walk, ready to run on the search pool: caught up and its bodies
     * copied first (as [search]), then [Pass.walk] reads the scope on one snapshot, outside the mutex.
     */
    class Pass(val scope: io.yamsergey.dta.protocol.network.HistoryScope, val walk: (stop: io.yamsergey.dta.protocol.network.PatternStop, onItem: (io.yamsergey.dta.protocol.network.FoundItem) -> Unit) -> io.yamsergey.dta.protocol.network.FindEnd)

    suspend fun find(query: NetworkQuery, limit: Int?): Pass {
        query.archiveScope?.let { asked -> return findArchived(query, limit, asked).let { Pass(unreadBeside(asked, it.scope), it.walk) } }
        var at: Pair<String?, HistoryContext>? = null
        var stopped: Pair<String?, HistoryContext>? = null
        var pausedNow = false
        var noRun = false
        val toCopy = mutex.withLock {
            val app = try { connection() } catch (e: Exception) { stopped = stoppedAt(e); pausedNow = e is io.yamsergey.dta.daemon.adb.AppPausedException; noRun = stopped == null && noRunToShow(query, e); if (stopped == null && !noRun) throw unread(e); null }
            if (app == null) return@withLock emptyList()
            check(sync(app)) { "this app keeps no history to search on this computer" }
            (if (needsBodies(query)) pending() else emptyList()).also { if (it.isEmpty()) at = epoch?.id to context!! }
        }
        // As [list]: with no run of a stopped app here, the archive answers and says the device was not read.
        if (noRun) return findArchived(query, limit, ALL_ARCHIVE).let { Pass(it.scope.copy(deviceNotRead = true), it.walk) }
        // D-060: the app is not running: the copy answers (nothing to copy from it), its last run said ended.
        if (stopped == null) copyAll(toCopy)
        val (epochId, ctx) = stopped ?: at ?: mutex.withLock { epoch?.id to context!! }
        val scope = scopeOf(query, epochId, ctx, stopped = stopped != null && !pausedNow).let {
            if (stopped != null) copyOf(it, epochId, pausedNow) else it.copy(hostLagRecords = lag.takeIf { behind -> behind > 0 })
        }
        return Pass(scope) { stop, onItem ->
            val view = if (query.archive) wholeView(epochId, ctx, stop) else liveView(epochId, ctx, runBound(epochId, ctx), stop)
            val archivedMarks = if (query.archive) store.epochs(device.key, packageName, io.yamsergey.dta.protocol.network.ArchiveScope(all = true)).associate { it.id to mark(it) } else emptyMap()
            val archivedIds = archivedMarks.keys.toList()
            view.find(query, limit) { item ->
                val mark = if (archivedIds.isEmpty() || (epochId != null && store.entry(epochId, item.entry.id) != null)) null
                else store.epochOf(archivedIds, item.entry.id)?.let { archivedMarks.getValue(it) }
                onItem(if (mark != null) item.copy(archived = mark) else item)
            }
        }
    }

    private fun findArchived(query: NetworkQuery, limit: Int?, scope: io.yamsergey.dta.protocol.network.ArchiveScope): Pass {
        val epochs = store.epochs(device.key, packageName, scope)
        val ids = epochs.map { it.id }
        val marks = epochs.associate { it.id to mark(it) }
        return Pass(explicitScope(scope, epochs)) { stop, onItem ->
            archiveView(epochs, stop).find(query, limit) { item -> onItem(item.copy(archived = store.epochOf(ids, item.entry.id)?.let { marks.getValue(it) })) }
        }
    }

    /**
     * Feature 065: the entries of the live history [query] lets through (Network's evaluator), for
     * the Timeline. Throws, saying why, when the app keeps no journal to copy.
     */
    suspend fun passing(query: NetworkQuery): io.yamsergey.dta.protocol.network.NetworkHistoryView.Passing {
        val toCopy = mutex.withLock {
            val app = connection()
            check(sync(app)) { "this app's network history is not copied to this computer, so Network's filters cannot be applied to its timeline" }
            if (needsBodies(query)) pending() else emptyList()
        }
        copyAll(toCopy)
        val (epochId, ctx) = mutex.withLock { epoch?.id to context!! }
        return liveView(epochId, ctx).passing(query)
    }

    private fun needsBodies(query: NetworkQuery): Boolean {
        val (filter, terms) = query.resolved()
        fun bodies(f: NetworkFilter) = f.bodyContains != null || f.requestContains != null || f.responseContains != null || f.hasPattern
        return terms.isNotEmpty() || filter?.let { bodies(it) || it.exclude?.any(::bodies) == true } == true
    }

    /**
     * The app answers itself (no storage): it is given the filters every app version knows; what
     * only the host can do (search words, host:, exclusions) is left out and said so.
     */
    
    /** D-060: the run whose process this daemon saw end, and when (the connection manager's "ended"). */
    @Volatile private var endedRun: Pair<String, Long>? = null

    /** D-060: the app's process ended at [atMs] (the connection manager saw it go): its current run ended then. */
    fun appEnded(atMs: Long) {
        val run = context?.runId?.takeIf { it.isNotEmpty() } ?: return
        // The earliest time the end was seen stays (an answer may have found the app gone first).
        if (endedRun?.first != run) endedRun = run to atMs
    }

    /**
     * [scope] of an answer from the copy of an app that is stopped or paused: the device's history was not read, so what the app
     * recorded after this computer last read it may be missing, and the answer says so and how to read it.
     */
    private fun copyOf(scope: io.yamsergey.dta.protocol.network.HistoryScope, epochId: String?, paused: Boolean): io.yamsergey.dta.protocol.network.HistoryScope =
        scope.copy(deviceNotRead = true, notRead = notReadSays(epochId, paused))

    private fun notReadSays(epochId: String?, paused: Boolean): String {
        val state = if (paused) "the app is paused (frozen by the system)" else "the app is not running"
        val ask = if (paused) "Open the app and ask again" else "Start the app and ask again, or read it with DTA on the device"
        val newest = epochId?.let { store.timeSpan(it).second }
            ?.let { java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(it)) }
        val says = if (newest == null) "$state: the history it recorded on the device was not read. $ask" else
            "$state: this answer is this computer's copy (newest entry $newest). What the app recorded on the device after this computer last read it was not read" +
                (behindNow.takeIf { it > 0 }?.let { " ($it records known unread)" } ?: "") + ". $ask"
        return says
    }

    /**
     * D-060 (071 edge "The app is not running"): when [e] says the app is not running and this computer holds a copy of
     * its history, the live epoch and the context to answer from: the last run received is the current one.
     * Null: answer [e] as it is (nothing copied, or another reason, e.g. an app running without DTA).
     */
    private fun stoppedAt(e: Throwable): Pair<String?, HistoryContext>? {
        if (e !is io.yamsergey.dta.daemon.adb.AppNotRunningException || e is io.yamsergey.dta.daemon.adb.AppWithoutDtaException) return null
        // 079: an app paused before this computer ever read it has no copy: the answer is an empty one, not an error (nothing is lost, nothing ended).
        val live = epoch ?: store.liveEpoch(device.key, packageName) ?: return if (e is io.yamsergey.dta.daemon.adb.AppPausedException) null to emptyContext() else null
        val known = context
        // This daemon had the app's run: it ended by now at the latest (the connection manager may say so later).
        // 079: a paused app did not end; its run goes on when it is opened.
        if (known != null && e !is io.yamsergey.dta.daemon.adb.AppPausedException) appEnded(clock())
        val ctx = known ?: store.runs(live.id).firstOrNull()?.let { emptyContext().copy(runId = it.runId) } ?: return null
        return live.id to ctx
    }

    /** 081 (D-430): with nothing to answer from, a stopped app's refusal still says that its recorded history was not read. */
    internal fun unread(e: Throwable): Throwable =
        if (e !is io.yamsergey.dta.daemon.adb.AppNotRunningException || e is io.yamsergey.dta.daemon.adb.AppWithoutDtaException || e is io.yamsergey.dta.daemon.adb.AppPausedException) e
        else io.yamsergey.dta.daemon.adb.HistoryUnreadException("${e.message}; the history it recorded on the device was not read. Start the app and ask again, or read it with DTA on the device")

    /**
     * 081 (D-430): `--archive-scope all` is answered by this computer alone and does not hold the current history. Beside a stopped or
     * paused app it says so, as every other answer does, and where the copy of the current history is listed.
     */
    private suspend fun unreadBeside(asked: io.yamsergey.dta.protocol.network.ArchiveScope, answer: io.yamsergey.dta.protocol.network.HistoryScope): io.yamsergey.dta.protocol.network.HistoryScope {
        if (asked.all != true) return answer
        val gone = try { connection(); return answer } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { e }
        if (gone !is io.yamsergey.dta.daemon.adb.AppNotRunningException || gone is io.yamsergey.dta.daemon.adb.AppWithoutDtaException) return answer
        val paused = gone is io.yamsergey.dta.daemon.adb.AppPausedException
        val copy = (epoch ?: store.liveEpoch(device.key, packageName))?.let {
            (if (paused) "the app is paused (frozen by the system)" else "the app is not running") +
                ": this answer holds the archived histories only; this computer's copy of the current one is listed with --archive. " +
                "What the app recorded on the device after this computer last read it was not read. " +
                if (paused) "Open the app and ask again" else "Start the app and ask again, or read it with DTA on the device"
        }
        // With nothing held, a paused app is still said paused; a stopped one needs no words of its own.
        return answer.copy(deviceNotRead = true, notRead = copy ?: if (paused) notReadSays(null, true) else null)
    }

    /**
     * D-296 (071 edge "No run received yet": the list is empty and says why; with the switch on, the archive shows): the app is not running
     * and this computer holds no run of it, so there is no current session to read; with the archive switch on the answer is the archive.
     */
    private fun noRunToShow(query: NetworkQuery, e: Throwable) =
        query.archive && e is io.yamsergey.dta.daemon.adb.AppNotRunningException && e !is io.yamsergey.dta.daemon.adb.AppWithoutDtaException

    private val ALL_ARCHIVE = io.yamsergey.dta.protocol.network.ArchiveScope(all = true)

    /**
     * Before an export: reads what the device held when asked, however long it takes, a page per hold of the mutex so that
     * others are answered between (each page said to whoever waits). Returns how many records stayed unread because the
     * app stopped answering, or null.
     */
    suspend fun catchUp(query: NetworkQuery): Long? {
        val progress = kotlin.coroutines.coroutineContext[io.yamsergey.dta.daemon.server.RequestProgress]
        var pagesLeft: Long? = null
        while (true) {
            val behind = mutex.withLock {
                try {
                    if (sync(connection(), pages = 1)) lag else 0L
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The archive, and what this computer kept of a stopped app, are exported with what is here.
                    if (query.archiveScope == null && stoppedAt(e) == null && !noRunToShow(query, e)) throw unread(e)
                    return behindNow.takeIf { it > 0 }
                }
            }
            progress?.made?.invoke()
            // What the app writes while this reads is not waited for: it would have no end on a busy app.
            val left = pagesLeft ?: (behind / pageSize + 1)
            if (behind == 0L || left == 0L) return null
            pagesLeft = left - 1
        }
    }

    /** Catches up with the journal without answering anything (the copy worker's loop). */
    suspend fun refresh() = mutex.withLock { sync(connection()) }

    /** The device cleared [clearedEntries]: those the host never read are counted on the archived epoch. */
    suspend fun cleared(clearedEntries: Int) = mutex.withLock {
        neverReceived = (clearedEntries - liveCount()).coerceAtLeast(0)
        // 011 US1: the cleared history is an archived epoch as soon as the clear answers, not at the next answer (D-006).
        try {
            sync(connection(), pages = 1)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // The next answer closes it.
        }
    }

    /**
     * An entry of the live history, else of the archive (marked); the archive answers with the app gone. Beside a stopped or
     * paused app the answer says the device was not read, as every read does (DELTA12), also to a daemon whose feed outlived it.
     */
    suspend fun entry(id: String): NetworkEntryDetail {
        // Asked first: a stopped app's run has ended before the answer is read.
        val gone = gone() ?: return held(id)
        val (liveId, ctx) = stoppedAt(gone) ?: return held(id)
        val says = notReadSays(liveId, gone is io.yamsergey.dta.daemon.adb.AppPausedException)
        // An entry of the current history is read from the copy without asking again for the app.
        val answer = if (liveId != null && store.entry(liveId, id) != null) liveView(liveId, ctx).entry(id) else held(id)
        return answer.copy(notRead = says)
    }

    /** What an answer from this computer's copy says beside a stopped or paused app, else null. */
    suspend fun notReadNow(): String? {
        val gone = gone() ?: return null
        val stopped = stoppedAt(gone) ?: return null
        return notReadSays(stopped.first, gone is io.yamsergey.dta.daemon.adb.AppPausedException)
    }

    /** That the app was not there when last asked (null failure: it did not answer), and when. */
    @Volatile private var askedAfter: Pair<Long, Throwable?>? = null

    /**
     * Why the app is not there, else null. A failure holds for a second (an export reads every entry, and a look for a stopped
     * app is a look at the device), and an app that does not answer is not waited for: its copy is read without it (D-033).
     */
    private suspend fun gone(): Throwable? {
        val now = clock()
        askedAfter?.takeIf { now - it.first in 0 until ASK_EVERY_MS }?.let { return it.second }
        var answered = false
        val failure = kotlinx.coroutines.withTimeoutOrNull(ASK_WAIT_MS) {
            try { connection(); null } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { e }
                .also { answered = true }
        }
        askedAfter = if (answered && failure == null) null else now to failure
        return failure
    }

    private suspend fun held(id: String): NetworkEntryDetail {
        // D-033: with the feed live this computer's copy follows the app within its lag, so an entry it holds is
        // answered from it — without asking the app and without the mutex, which the feed's batches wait for (a
        // busy app took seconds to say its journal's identity, and archiving waited as long). Archived epochs never change.
        if (feedSub != null) {
            val e = epoch
            val ctx = context
            if (e != null && ctx != null && store.entry(e.id, id) != null) return liveView(e.id, ctx).entry(id)
        }
        store.findArchived(device.key, packageName, id)?.let { (archivedEpoch, _) ->
            if (epoch?.let { store.entry(it.id, id) } == null) return archiveView(listOf(archivedEpoch)).entry(id).copy(archived = mark(archivedEpoch))
        }
        // D-009/D-033: with the feed live, an entry this computer holds nowhere may still be on its way in a batch:
        // the app answers for it, asked without a catch-up and without the mutex (it reads its whole journal for it).
        if (feedSub != null) return fromAppJournal(DtaJson.decodeFromJsonElement(NetworkEntryDetail.serializer(), connection().request("network_entry", buildJsonObject { put("id", id) })))
        // D-033: what only the app can answer is asked after the mutex is let go: it reads its whole journal.
        val (detail, askApp) = entryLocked(id)
        detail?.let { return it }
        return fromAppJournal(DtaJson.decodeFromJsonElement(NetworkEntryDetail.serializer(), askApp!!.request("network_entry", buildJsonObject { put("id", id) })))
    }

    /**
     * Feature 079: the entries [ids] name, as this computer holds them (the live run, else the archive), in one read: no app
     * is asked and no mutex taken, as `entry` does for one it holds. An id held nowhere is left out.
     */
    fun entries(ids: Set<String>): Map<String, NetworkEntry> {
        val live = liveOrStored()
        val out = HashMap<String, NetworkEntry>()
        for (id in ids) {
            val found = live?.let { store.entry(it.id, id) } ?: store.findArchived(device.key, packageName, id)?.second
            if (found != null) out[id] = found
        }
        return out
    }

    /** D-190: the highest journal number this host ever stored per run: what lies at or below it was once DTA's history. */
    private val covered = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun seqOf(id: String) = id.substringAfterLast(':').toLongOrNull()

    private fun noteCovered(records: List<NetworkEntry>) = records.forEach { r -> seqOf(r.id)?.let { n -> covered.merge(r.runId, n, ::maxOf) } }

    /**
     * D-190 (decision 2026-12-12): an entry only the app still holds is said to come from its journal when DTA's history once held
     * it (it is at or below what this host stored for its run: deleted since). One above that is just not copied yet: normal flow, no marker.
     */
    private fun fromAppJournal(d: NetworkEntryDetail): NetworkEntryDetail {
        val n = seqOf(d.entry.id) ?: return d
        if (n > (covered[d.entry.runId] ?: return d)) return d
        return d.copy(degraded = d.degraded.orEmpty() + io.yamsergey.dta.protocol.rpc.DegradationMarker(
            "history", "from the app's journal on the device; DTA's history no longer has it (deleted)"))
    }

    /** Under the mutex: the answer this computer has, or the app to ask (outside it). */
    private suspend fun entryLocked(id: String): Pair<NetworkEntryDetail?, AppConnection?> = mutex.withLock {
        val app = runCatching { connection() }.getOrNull()
        if (app != null) {
            if (!sync(app)) return null to app
            if (epoch?.let { store.entry(it.id, id) } != null) return liveView(epoch?.id, context ?: emptyContext()).entry(id) to null
        }
        val (archivedEpoch, _) = store.findArchived(device.key, packageName, id) ?: run {
            // 079 FR-008 / 071: a paused or stopped app answers an entry from the copy as a list does (its live run is the copy's current one).
            if (app == null) {
                val gone = runCatching { connection() }.exceptionOrNull()
                if (gone != null) {
                    val (liveId, ctx) = stoppedAt(gone) ?: throw unread(gone)
                    if (liveId == null || store.entry(liveId, id) == null) throw unread(gone)
                    return liveView(liveId, ctx).entry(id) to null
                }
            }
            // D-009: subscribed, a record the app wrote may still be on its way in a batch; the app answers for it.
            if (app != null && feedSub != null) return null to app
            return liveView(epoch?.id, context ?: emptyContext()).entry(id) to null
        }
        archiveView(listOf(archivedEpoch)).entry(id).copy(archived = mark(archivedEpoch)) to null
    }

    /**
     * The live epoch: the one this daemon reads, else the one stored for the app. A daemon started after the app stopped
     * has read nothing, and what an earlier one copied of the last run is still here (DELTA12).
     */
    private fun liveOrStored(): Epoch? = epoch ?: store.liveEpoch(device.key, packageName)

    /** A body as the host holds it (live or archived), or null when it has not been copied. */
    suspend fun storedBody(id: String, part: BodyPart): Pair<BodyInfo, ByteArray>? = mutex.withLock {
        val (epochId, entry) = liveOrStored()?.let { e -> store.entry(e.id, id)?.let { e.id to it } }
            ?: store.findArchived(device.key, packageName, id)?.let { (e, entry) -> e.id to entry }
            ?: return null
        val info = NetworkHistoryView.bodyOf(entry, part) ?: return null
        // 070 E13: a body its preview holds whole is in the record, not in a file.
        info.wholeText()?.let { return info to it.toByteArray(Charsets.UTF_8) }
        // An empty body has no file: nothing of it is missing (DELTA12).
        if (info.storedBytes == 0L) return info to ByteArray(0)
        val sha = store.bodyRef(epochId, id, part)?.sha256 ?: return null
        val bytes = store.openBody(sha)?.use { it.readBytes() } ?: return null
        info to bytes
    }

    /** Archived epochs answer the same queries from the host alone (US4), read from disk (feature 069). */
    private suspend fun archived(query: NetworkQuery, scope: io.yamsergey.dta.protocol.network.ArchiveScope): NetworkPage {
        val epochs = store.epochs(device.key, packageName, scope)
        val page = archivePass(query, epochs) { v -> v.list(query) }
        val ids = epochs.map { it.id }
        val marks = epochs.associate { it.id to mark(it) }
        return page.copy(
            archived = page.entries.mapNotNull { e -> store.epochOf(ids, e.id)?.let { e.id to marks.getValue(it) } }.toMap().ifEmpty { null },
            scope = explicitScope(scope, epochs),
        )
    }

    /**
     * D-114 (071 FR-008): a pass over archived [epochs] stops when its caller is cancelled, also inside a match:
     * on the search pool when it reads bodies (as [livePass]), else on the caller.
     */
    private suspend fun <T> archivePass(query: NetworkQuery, epochs: List<Epoch>, pass: (NetworkHistoryView) -> T): T {
        val runner = searches
        if (runner != null && needsBodies(query)) return runner.run { stop -> pass(archiveView(epochs, stop)) }
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        return pass(archiveView(epochs, io.yamsergey.dta.protocol.network.PatternStop { job?.isActive == false }))
    }

    /** Feature 071: an explicit archived part answered instead of the switch's scope. */
    private fun explicitScope(scope: io.yamsergey.dta.protocol.network.ArchiveScope, epochs: List<Epoch>) =
        io.yamsergey.dta.protocol.network.HistoryScope(archive = false, entries = epochs.sumOf { store.networkCount(it.id).toLong() }, explicit = scope.text())

    /** [epochs] (in the order they were opened) as one answer reads them, from disk (feature 069). */
    private fun archiveView(epochs: List<Epoch>, stop: io.yamsergey.dta.protocol.network.PatternStop = io.yamsergey.dta.protocol.network.PatternStop.NONE): NetworkHistoryView {
        val ids = epochs.map { it.id }
        val stored = ids.sumOf { store.entryCount(it) }
        val context = HistoryContext(
            runId = "",
            coverage = io.yamsergey.dta.protocol.network.Coverage(searched = stored, stored = stored, persisted = true),
            capture = io.yamsergey.dta.protocol.rpc.CapabilityStatus("network", io.yamsergey.dta.protocol.rpc.CapabilityStatus.Status.AVAILABLE),
        )
        fun byId(id: String): NetworkEntry? = store.epochOf(ids, id)?.let { store.entry(it, id) }
        return NetworkHistoryView.over(
            store.sources({ ids }), { context },
            { entry, part ->
                val info = NetworkHistoryView.bodyOf(entry, part)
                // A preview that is all of the body is the body (as for the live epoch: no disk read).
                info?.wholeText()?.let { return@over NetworkFilterEval.BodyBytes(it.toByteArray(Charsets.UTF_8), true) }
                val raw = info?.let { store.epochOf(ids, entry.id)?.let { e -> rawBody(e, entry.id, part) } }
                raw?.let { BodyCodec.decode(it, info.encoding).let { d -> NetworkFilterEval.BodyBytes(d.bytes, d.decoded) } }
            },
            { entry, part -> decodedJson(entry, part, store.epochOf(ids, entry.id), ::byId) },
            readEnvelope, { stop }, bodyGone = { e, p -> bodyGone(store.epochOf(ids, e.id), e, p) },
        )
    }

    private fun rawBody(epochId: String, entryId: String, part: BodyPart): ByteArray? {
        val sha = store.bodyRef(epochId, entryId, part)?.sha256 ?: return null
        return store.openBody(sha)?.use { it.readBytes() }
    }

    /** A host-held binary body as the app's schemas decode it; null when none applies or it is not here. */
    private fun decodedJson(entry: NetworkEntry, part: BodyPart, epochId: String?, byId: (String) -> NetworkEntry?): String? {
        val d = decoding()
        if (d === io.yamsergey.dta.daemon.network.proto.BodyDecoding.NONE || epochId == null) return null
        val info = NetworkHistoryView.bodyOf(entry, part) ?: return null
        val mappingPart = when (part) {
            BodyPart.REQUEST, BodyPart.APP_REQUEST -> io.yamsergey.dta.daemon.network.proto.MappingPart.REQUEST
            BodyPart.RESPONSE, BodyPart.APP_RESPONSE -> io.yamsergey.dta.daemon.network.proto.MappingPart.RESPONSE
            BodyPart.MESSAGE, BodyPart.APP_MESSAGE -> io.yamsergey.dta.daemon.network.proto.MappingPart.MESSAGE
        }
        val target = when (entry) {
            is HttpEntry -> io.yamsergey.dta.daemon.network.proto.BodyTarget(entry.url, entry.method, mappingPart, null, info.contentType)
            is io.yamsergey.dta.protocol.network.WsMessageEntry -> {
                val socket = byId(entry.connectionId) as? WsConnectionEntry ?: return null
                io.yamsergey.dta.daemon.network.proto.BodyTarget(socket.url, null, mappingPart, entry.direction, info.contentType)
            }
            else -> return null
        }
        val raw = rawBody(epochId, entry.id, part) ?: return null
        return runCatching { d.decode(target, raw, info).json }.getOrNull()
    }

    private fun mark(e: Epoch) = io.yamsergey.dta.protocol.network.ArchivedMark(e.id, e.reason ?: EpochCloseReason.UNKNOWN, e.closedMs ?: 0, store.versionOf(e.id))

    /** Catches up with the journal; false when the app keeps no journal (it answers itself). */
    /**
     * [between]: called under the mutex after each page but the last; it may let others hold the
     * mutex meanwhile (the background catch-up). If the cursor or the epoch moved meanwhile, the
     * round ends there, and the next one reads from where the store is.
     */
    private suspend fun sync(app: AppConnection, pages: Int = queryPages(), between: (suspend () -> Unit)? = null): Boolean {
        val identity = DtaJson.decodeFromJsonElement(JournalIdentityResult.serializer(), app.request("network_identity"))
        stallSaid = null // it answers
        archiving = identity.persisted
        if (!identity.persisted) return false
        context = identity.context
        deviceEntries = identity.entries
        var current = currentEpoch(app, identity)
        val saved = store.cursor(device.key, packageName)
        // Feature 068: subscribed to this journal, the feed brings what is written; no page is read.
        // D-009: only a subscription on this very channel; one of an earlier connection (the app restarted) brings nothing.
        if (feedSub != null) {
            if (feedConnection === app && saved?.journalId == identity.journalId) { lag = 0; return true }
            feedSub = null
        }
        var position = saved?.position
        var lastId = saved?.lastId
        // The first page starts on the line of the last record read, so reading it also checks it (feature 046).
        var check = previousLine(position)
        // A page that only finds the journal rolled back does not count: the next one reads from its start.
        var read = 0
        while (read < pages || (between == null && readsInBackground && behindNow in 1..shortBacklogRecords)) run page@{
            val params = buildJsonObject {
                (check ?: position)?.let { put("after", it) }
                // One more for the record checked, so that every page moves on.
                put("limit", if (check != null) pageSize + 1 else pageSize)
            }
            val page = DtaJson.decodeFromJsonElement(JournalPageResult.serializer(), app.request("network_journal", params))
            // The journal changed while reading: the next answer starts the new epoch.
            if (page.journalId != identity.journalId) return true
            var records = page.records
            var next = page.next
            check?.let { line ->
                check = null
                when (continuity(app, line, lastId, records.firstOrNull(), identity)) {
                    Continuity.SAME -> records = records.drop(1)
                    Continuity.GOES_ON -> if (records.isEmpty() && next == line) next = position!!
                    Continuity.ROLLED_BACK -> {
                        current = reopen(app, current, identity)
                        position = null
                        lastId = null
                        return@page
                    }
                }
            }
            read++
            if (records.isNotEmpty()) {
                val created = store.putEntries(current.id, records).also { noteCovered(records) }
                // Feature 068: small bodies come with their records; nothing is asked for them.
                storeBodies(current.id, page.bodies)
                putLive(current.id, records, created)
                lastId = records.last().id
            }
            position = next
            store.setCursor(device.key, packageName, identity.journalId, position, lastId)
            catchingUpNow = if (page.end) 0 else page.remaining.toLong().coerceAtLeast(1)
            behindNow = catchingUpNow
            if (page.end) {
                lag = 0
                acknowledge(app)
                return true
            }
            if (between != null && read < pages) {
                between()
                if (epoch?.id != current.id || store.cursor(device.key, packageName)?.position != position) {
                    lag = behindNow
                    return true
                }
            }
        }
        lag = behindNow
        return true
    }

    private enum class Continuity { SAME, GOES_ON, ROLLED_BACK }

    /** Feature 068: what [apply] did with a batch. */
    enum class Applied { APPLIED, DUPLICATE, GAP, STALE }

    /**
     * Feature 068 (research R7): every entry the archive takes, for watchers (the plugin, agents,
     * `--follow`). Never waits: a watcher that falls behind is told how many it missed with the next one.
     */
    private val appliedFlow = kotlinx.coroutines.flow.MutableSharedFlow<io.yamsergey.dta.protocol.network.NetworkEntryEvent>(extraBufferCapacity = APPLIED_BUFFER)
    val applied: kotlinx.coroutines.flow.SharedFlow<io.yamsergey.dta.protocol.network.NetworkEntryEvent> = appliedFlow
    private var missed = 0

    /** Feature 068: this app's history is in a journal this computer archives (else the app's own events are its live entries). */
    @Volatile
    var archiving: Boolean = false
        private set

    private fun emitApplied(entry: NetworkEntry, created: Boolean) {
        if (appliedFlow.subscriptionCount.value == 0) return
        val change = if (created) io.yamsergey.dta.protocol.network.EntryChange.CREATED else io.yamsergey.dta.protocol.network.EntryChange.UPDATED
        if (appliedFlow.tryEmit(io.yamsergey.dta.protocol.network.NetworkEntryEvent(entry.summary(), change, missed.takeIf { it > 0 }))) missed = 0 else missed++
    }

    /** Feature 068: the subscription this computer holds on the app's journal, if any. */
    @Volatile
    private var feedSub: String? = null

    /** The channel [feedSub] was opened on. */
    @Volatile
    private var feedConnection: AppConnection? = null

    val feedLive: Boolean get() = feedSub != null

    /**
     * Feature 068 (research R1): reads the journal to its end by pages, then subscribes from there;
     * from then on the app sends each record as it writes it ([apply]). Under the mutex, so a batch
     * that arrives before the answer waits for it. Null when there is no journal or it is not read
     * to its end yet.
     */
    suspend fun openFeed(): io.yamsergey.dta.protocol.network.FeedOpenResult? {
        readsInBackground = true
        try {
            mutex.lock()
            // Only once it holds the mutex: an answer that took it first (dialling the app) reads its own page,
            // else it would read none and say it is caught up (fix-g: D-004/D-010/D-015).
            catchingUpInBackground = true
            try {
                val app = connection()
                feedSub = null
                // One round reads up to the budget of pages, but lets go of the mutex between them:
                // a query beside the catch-up waits for a page, not for the round.
                val read = sync(app, pages = catchUpBudgetPages, between = {
                    mutex.unlock()
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { mutex.lock() }
                })
                if (!read || lag > 0) return null
                return subscribe(app)
            } finally {
                mutex.unlock()
            }
        } finally {
            catchingUpInBackground = false
        }
    }

    /** Subscribes from the position this computer holds; under the mutex, read to the journal's end. */
    private suspend fun subscribe(app: AppConnection): io.yamsergey.dta.protocol.network.FeedOpenResult? {
        val saved = store.cursor(device.key, packageName) ?: return null
        val params = DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.FeedOpenParams.serializer(),
            io.yamsergey.dta.protocol.network.FeedOpenParams(saved.journalId, saved.position ?: "0:0")).jsonObject
        val result = DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.FeedOpenResult.serializer(), app.request("network_feed_open", params))
        feedSub = result.subscription
        feedConnection = app
        return result
    }

    /**
     * Feature 068 (research R6): a batch of the subscription goes into the archive when it starts at
     * the position this computer holds; one it already has is skipped; a gap ends the subscription
     * (pages are read again); one of an earlier subscription is not taken.
     */
    suspend fun apply(batch: io.yamsergey.dta.protocol.network.FeedBatch, receivedMs: Long = clock()): Applied = mutex.withLock {
        if (batch.subscription != feedSub) return Applied.STALE
        val saved = store.cursor(device.key, packageName)
        val current = epoch
        if (saved == null || current == null || saved.journalId != batch.journalId) { feedSub = null; return Applied.GAP }
        val position = saved.position ?: "0:0"
        if (batch.from != position) {
            if (cursorAtOrBefore(batch.to, position)) return Applied.DUPLICATE
            feedSub = null
            return Applied.GAP
        }
        var lastId = saved.lastId
        if (batch.records.isNotEmpty()) {
            val created = store.putEntries(current.id, batch.records).also { noteCovered(batch.records) }
            storeBodies(current.id, batch.bodies)
            putLive(current.id, batch.records, created)
            lastId = batch.records.last().id
        }
        store.setCursor(device.key, packageName, batch.journalId, batch.to, lastId)
        lag = 0
        batch.waitedMs?.let { waited -> clock().let { now -> feedLags.addLast(now to waited + (now - receivedMs).coerceAtLeast(0)) } }
        runCatching { acknowledge(connection()) }
        Applied.APPLIED
    }

    /** Feature 068: the app ended the subscription; pages are read again before the next one. */
    fun feedEnded(ended: io.yamsergey.dta.protocol.network.FeedEnded) {
        if (ended.subscription == feedSub) feedSub = null
    }

    /**
     * Feature 068: an event of the app's channel. A feed batch goes in ([apply]); the subscription
     * ends when the app ends it or says it dropped events (a batch may be among them).
     */
    suspend fun onAppEvent(event: io.yamsergey.dta.protocol.rpc.Event) {
        // Before waiting for the archive: that wait is part of how far behind it is.
        val received = clock()
        when (event.name) {
            io.yamsergey.dta.protocol.network.FeedBatch.EVENT -> event.data?.let {
                runCatching { DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.FeedBatch.serializer(), it) }.getOrNull()
            }?.let { apply(it, received) }
            io.yamsergey.dta.protocol.network.FeedEnded.EVENT -> event.data?.let {
                runCatching { DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.FeedEnded.serializer(), it) }.getOrNull()
            }?.let { feedEnded(it) }
            EVENTS_DROPPED -> feedSub = null
        }
    }

    /** Feature 068: the app's channel is another one (reconnected): its subscription is gone. */
    fun connectionChanged() {
        feedSub = null
    }

    private fun storeBodies(epochId: String, bodies: List<io.yamsergey.dta.protocol.network.FeedBody>?) {
        bodies?.forEach { b -> b.bytes().inputStream().use { store.putBody(epochId, b.entryId, b.part, it) } }
    }

    /**
     * Is this still the journal the daemon was reading (feature 046)? An emulator's snapshot takes
     * the journal back with its id, so the id alone cannot say. [first] is what the journal has on
     * the [line] of the last record read, [lastId].
     */
    private suspend fun continuity(app: AppConnection, line: String, lastId: String?, first: NetworkEntry?, identity: JournalIdentityResult): Continuity {
        val coverage = identity.context.coverage
        // Feature 066: entries the device removed after archiving are gone the same way as evicted ones.
        val removed = coverage.evicted + (coverage.archivedOnly?.values?.sum() ?: 0)
        if (lastId == null) {
            // No record was read at this position: only one beyond the journal shows.
            return if (first == null && removed == 0) Continuity.ROLLED_BACK else Continuity.GOES_ON
        }
        // D-031: the last record read, not only its entry: a pending and a finished record of one entry share its id,
        // so the entry's earlier record on that line (the journal went back past its completion) is not it.
        val last = epoch?.let { store.entry(it.id, lastId) }
        fun isLast(record: NetworkEntry?) = record != null && record.id == lastId && (last == null || record == last)
        if (isLast(first)) return Continuity.SAME
        // Feature 066: the device removed what this computer archived up to there; a missing line is that, not a rollback.
        coverage.archivedThrough?.let { through -> if (cursorAtOrBefore(line, through)) return Continuity.GOES_ON }
        val time = last?.timeMs
        val evicted = removed > 0 && (coverage.earliestMs == null || time == null || time <= coverage.earliestMs!!)
        if (evicted) return Continuity.GOES_ON
        // That line was cut when read (being written, or a crash): the record is one line earlier.
        val earlier = previousLine(line) ?: return Continuity.ROLLED_BACK
        val params = buildJsonObject {
            put("after", earlier)
            put("limit", 1)
        }
        val before = DtaJson.decodeFromJsonElement(JournalPageResult.serializer(), app.request("network_journal", params))
        return if (isLast(before.records.firstOrNull())) Continuity.GOES_ON else Continuity.ROLLED_BACK
    }

    /** The journal went back: what was read is archived, and it is read again from its start. */
    private suspend fun reopen(app: AppConnection, current: Epoch, identity: JournalIdentityResult): Epoch {
        store.closeEpoch(current.id, clock(), EpochCloseReason.ROLLED_BACK, neverReceived)
        neverReceived = 0
        val opened = store.openEpoch(device, packageName, installation(app), identity.journalId, clock())
        resetLive()
        store.setCursor(device.key, packageName, identity.journalId, null)
        epoch = opened
        return opened
    }

    /** True when `segment:line` [position] is at or before [other]. */
    private fun cursorAtOrBefore(position: String, other: String): Boolean {
        fun parts(p: String) = p.split(':').takeIf { it.size == 2 }?.let { (s, l) -> (s.toIntOrNull() ?: return null) to (l.toIntOrNull() ?: return null) }
        val (a, b) = parts(position) ?: return false
        val (c, d) = parts(other) ?: return false
        return a < c || (a == c && b <= d)
    }

    /** The position one line earlier, for a `segment:line` position; null when there is none. */
    private fun previousLine(position: String?): String? {
        val parts = position?.split(':')?.takeIf { it.size == 2 } ?: return null
        val line = parts[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return "${parts[0]}:${line - 1}"
    }

    /** The open epoch of this journal; a different journal closes the old one (the archive) and opens one. */
    private suspend fun currentEpoch(app: AppConnection, identity: JournalIdentityResult): Epoch {
        // Feature 069: nothing of the epoch is read here; answers read it from disk.
        val known = epoch ?: store.liveEpoch(device.key, packageName)?.also { resetLive() }
        val cursor = store.cursor(device.key, packageName)
        if (known != null && cursor?.journalId == identity.journalId && known.journalId == identity.journalId) return known.also { epoch = it }
        val installation = installation(app)
        known?.let {
            store.closeEpoch(it.id, clock(), closeReason(identity, store.installationOf(it.id), installation), neverReceived)
            neverReceived = 0
        }
        val opened = store.openEpoch(device, packageName, installation, identity.journalId, clock())
        resetLive()
        store.setCursor(device.key, packageName, identity.journalId, null)
        epoch = opened
        return opened
    }

    /**
     * Why the device forgot (research R7): a clear says so; new storage is a new build when the
     * version changed, a reinstall when only the install time did, else the app's data was wiped.
     */
    private fun closeReason(identity: JournalIdentityResult, before: InstallationInfo?, now: InstallationInfo): EpochCloseReason = when {
        identity.reason == "cleared" -> EpochCloseReason.CLEARED
        identity.reason != "storage-new" || before == null -> EpochCloseReason.UNKNOWN
        before.versionCode != now.versionCode || before.versionName != now.versionName || before.signingSha256 != now.signingSha256 -> EpochCloseReason.NEW_BUILD
        before.lastUpdateMs != now.lastUpdateMs -> EpochCloseReason.REINSTALLED
        else -> EpochCloseReason.DATA_WIPED
    }

    private suspend fun installation(app: AppConnection): InstallationInfo {
        val report = runCatching { DtaJson.decodeFromJsonElement(IdentityReport.serializer(), app.request("identity")) }.getOrNull()
        val a = report?.app ?: return InstallationInfo()
        return InstallationInfo(a.versionName, a.versionCode, a.lastUpdateMs, a.signingSha256)
    }

    /** A body of a finished entry not on the host yet. */
    data class PendingBody(val entryId: String, val part: BodyPart, val bytes: Long)

    /** Bodies of finished entries in the live epoch that the host has not copied (US7). */
    suspend fun pendingBodies(): List<PendingBody> = mutex.withLock { pending() }

    private fun pending(): List<PendingBody> = epoch?.let { e -> store.pendingBodies(e.id).map { (id, part, bytes) -> PendingBody(id, part, bytes) } }.orEmpty()

    /** Entries of the live epoch on this computer. */
    private fun liveCount(): Int = epoch?.let { store.entryCount(it.id) } ?: 0

    private fun inFlight(entry: NetworkEntry): Boolean = when (entry) {
        is HttpEntry -> entry.state == HttpState.PENDING
        is WsConnectionEntry -> entry.state == WsState.OPEN || entry.state == WsState.CONNECTING
        else -> false
    }

    /**
     * Bodies a body search needs, copied to the host first, newest first (the first page), for at
     * most [searchCopyMs]; one the copy worker is copying is left to it. The copy worker copies
     * every body in time.
     */
    private suspend fun copyAll(bodies: List<PendingBody>) {
        val deadline = clock() + searchCopyMs
        for (body in bodies.asReversed()) {
            if (clock() >= deadline) break
            copyBody(body.entryId, body.part)
        }
    }

    /**
     * Copies one body of the live epoch in [CHUNK] ranges over the app's channel, resuming a
     * partial copy; [paced] runs after each chunk with its bytes and round-trip (the worker's
     * budget). A lost link propagates (the copy resumes later); a body the app no longer has is
     * marked "not archived" with the reason.
     */
    suspend fun copyBody(entryId: String, part: BodyPart, paced: suspend (bytes: Long, ms: Long) -> Unit = { _, _ -> }) {
        val e = epoch ?: return
        val key = entryId to part
        if (!store.isPending(e.id, entryId, part) || !copying.add(key)) return
        try {
            // D-315: "Keep on disk" turned during the copy: again from the start, in the store the history goes to now.
            while (!copyOne(e, entryId, part, paced)) Unit
        } finally {
            copying.remove(key)
        }
    }

    /** False when the store was switched meanwhile and the body is to be copied again. */
    private suspend fun copyOne(e: Epoch, entryId: String, part: BodyPart, paced: suspend (bytes: Long, ms: Long) -> Unit): Boolean {
        // A body all in its preview (a small text message): its record is its copy (070 E13); nothing to fetch.
        if (store.entry(e.id, entryId)?.let { NetworkHistoryView.bodyOf(it, part)?.wholeText() } != null) {
            store.dropPending(e.id, entryId, part)
            copied.tryEmit(entryId)
            return true
        }
        val app = connection()
        val partial = store.partial(e.id, entryId, part)
        val partName = DtaJson.encodeToJsonElement(BodyPart.serializer(), part).jsonPrimitive.content
        try {
            while (true) {
                val offset = partial.size
                val started = clock()
                val response = app.requestFull(
                    "network_body_range",
                    buildJsonObject {
                        put("id", entryId)
                        put("part", partName)
                        put("offset", offset)
                        put("length", CHUNK)
                    },
                )
                val range = DtaJson.decodeFromJsonElement(BodyRangeResult.serializer(), response.result)
                response.binaryPayloads.forEach(partial::append)
                paced(range.bytes, clock() - started)
                if (range.bytes <= 0 || partial.size >= range.totalBytes) break
            }
            partial.input().use { store.putBody(e.id, entryId, part, it) }
            partial.delete()
            copied.tryEmit(entryId)
        } catch (lost: ConnectionLostException) {
            throw lost
        } catch (timeout: RequestTimeoutException) {
            throw timeout
        } catch (_: PartialMovedException) {
            partial.delete()
            return false
        } catch (_: ArchivingStoppedException) {
            // Stated in coverage (archivingStopped).
        } catch (gone: SidekickRpcException) {
            // Only the app saying it has no such body makes it lost: the archive acknowledgement then lets the device drop it.
            partial.delete()
            store.markNotArchived(e.id, entryId, part, "the app no longer had it: ${gone.message ?: "no body"}")
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // The answer gave way or the daemon stops: the partial copy resumes later.
            throw cancelled
        } catch (_: Exception) {
            // A failure on this computer (its files): the body stays pending, copied again later.
            partial.delete()
        }
        return true
    }

    /** The body is all in its preview (a small message, a short answer): searched as is, no copy needed for it. */
    private fun whole(entry: NetworkEntry?, part: BodyPart): Boolean =
        entry != null && NetworkHistoryView.bodyOf(entry, part)?.wholeText() != null

    /** D-314 review: the host holds no copy of the body and will get none: the copy found the app no longer had it. */
    private fun bodyGone(epochId: String?, entry: NetworkEntry, part: BodyPart): Boolean =
        epochId != null && store.bodyRef(epochId, entry.id, part)?.notArchived != null

    private fun hostBodyBytes(epochId: String?, entry: NetworkEntry, part: BodyPart): NetworkFilterEval.BodyBytes? {
        val info = NetworkHistoryView.bodyOf(entry, part) ?: return null
        // Feature 067: a preview that is all of the body is the body (and costs no store lookup).
        info.wholeText()?.let { return NetworkFilterEval.BodyBytes(it.toByteArray(Charsets.UTF_8), true) }
        epochId ?: return null
        val sha = store.bodyRef(epochId, entry.id, part)?.sha256 ?: return null
        val raw = store.openBody(sha)?.use { it.readBytes() } ?: return null
        val decoded = BodyCodec.decode(raw, info.encoding)
        return NetworkFilterEval.BodyBytes(decoded.bytes, decoded.decoded)
    }

    companion object {
        private const val CHUNK = 256L * 1024
        /** Feature 066: acknowledgements at most this often per app, and at most this many entries kept for their bodies. */
        const val ACK_EVERY_MS = 10_000L
        /** DELTA12: how often reads ask whether the app is there, and how long one waits for that. */
        const val ASK_EVERY_MS = 1_000L
        const val ASK_WAIT_MS = 3_000L
        /** Feature 068: entries held for a watcher that has not taken them yet. */
        const val APPLIED_BUFFER = 65_536
        /** The app's word that a session's events were dropped (its SessionHub). */
        const val EVENTS_DROPPED = "network.events-dropped"
        /** How far back [DeviceHistory.feedLagMs] looks. */
        const val LAG_WINDOW_MS = 10_000L
        /** How long [history] waits for its full answer before it answers with what is known. */
        const val HISTORY_WAIT_MS = 300L
        /** How long a clear waits for the copy of what this computer does not have yet. */
        const val CLEAR_COPY_MS = 20_000L
        /** How often a clear looks again at a body another copy is taking. */
        private const val CLEAR_WAIT_MS = 20L
        // Measured on an emulator, about 95 ms per 1000 records over the 1.35 s of a first connection: a normal restart leaves about 10k.
        private const val SHORT_BACKLOG_RECORDS = 12_000L
        /** Feature 067: an answer's own body copying; measured, a backlog of 100k bodies took 871 s. */
        const val SEARCH_COPY_MS = 2_000L
        const val MAX_KEEP = 2_000

        /**
         * Feature 040: the app answers a list itself — given the filters every app version knows;
         * search words, host: and exclusions are left out and the page says so.
         */
        suspend fun appAnswers(app: AppConnection, query: NetworkQuery): NetworkPage {
            val (filter, terms) = query.resolved()
            // Feature 053: body patterns stay here too: an app could read them as nothing at all.
            val unsupported = terms.isNotEmpty() || filter?.host != null || filter?.exclude != null || filter?.hasPattern == true || filter?.source != null
            val sent = query.copy(q = null, filter = filter?.withoutPatterns()?.copy(host = null, exclude = null, source = null)?.takeIf { it != NetworkFilter() })
            val page = DtaJson.decodeFromJsonElement(NetworkPage.serializer(), app.request("network_list", sent.toJson()))
            if (!unsupported) return page
            return page.copy(degraded = page.degraded.orEmpty() + DegradationMarker(NetworkHistoryView.CAPABILITY, DegradationCodes.NETWORK_SEARCH_UNAVAILABLE))
        }
    }
}
