package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.present.network.EntryKind
import io.yamsergey.dta.present.network.EntryRow
import io.yamsergey.dta.present.network.EntryRows
import io.yamsergey.dta.protocol.network.Coverage
import io.yamsergey.dta.protocol.network.EntryKind as WireKind
import io.yamsergey.dta.protocol.network.FeedBatch
import io.yamsergey.dta.protocol.network.FeedEnded
import io.yamsergey.dta.protocol.network.LinkEntry
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkFilter
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.QueryLine
import io.yamsergey.dta.protocol.network.RunScope
import io.yamsergey.dta.protocol.network.SavedFilters
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.sidecar.link.FeedListener
import io.yamsergey.dta.sidecar.link.NetworkApi
import kotlinx.serialization.json.jsonObject
import java.util.TimeZone

/**
 * The network list (feature 081, US1): pages from `network_list` (the same query language as the plugin and the CLI,
 * passed unchanged), more on scroll, live inserts from the app's feed. Plain Kotlin, no views: the screen reads
 * [state] and is told through [onChange]. Calls block; the screen runs them off the main thread, one at a time.
 */
class NetworkListModel(
    private val api: NetworkApi,
    private val pageSize: Int = PAGE,
    private val zone: TimeZone = TimeZone.getDefault(),
    /** Runs a task later on the thread that makes the model's calls. A feed event arrives on the connection's reader thread, which is the one that delivers the answer a blocked call waits for: it must not wait for the model. */
    private val post: (() -> Unit) -> Unit = { it() },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Runs a task after a delay without holding the worker (the screen's main-thread handler); the default runs it at once. */
    private val later: (delayMs: Long, task: () -> Unit) -> Unit = { _, task -> task() },
    /** The computer's saved filters (FR-014): applied to every read, shown as their own row; null when the screen has none. */
    private val saved: SavedChips? = null,
) {
    /** One-tap filters; each is one word of the query line. */
    enum class Chip(val label: String, val word: String) {
        ERRORS("Errors", "status:error"),
        SLOW("Slow", "duration:>1s"),
        HTTP("HTTP", "kind:http"),
        WEBSOCKET("WebSocket", "kind:ws"),
        CHANGED("Changed", "has:intervention"),
    }

    /** A row as the screen draws it: the plugin's row ([EntryRows]) in the sidecar's words. */
    class Item(val entry: NetworkEntry, make: () -> EntryRow) {
        /** Worked out when first drawn: a page holds 200 rows and a screen shows a few, and on a cold start each costs. */
        val row: EntryRow by lazy(make)
        val id: String get() = entry.id
        val status: String get() = row.outcome.text

        /** The status column's own word, short enough for it: the code, "WS" for a socket, "…" while pending. */
        val statusCell: String
            get() = when {
                row.kind == EntryKind.WS_CONNECTION -> "WS"
                status == "pending" -> "…"
                status == "process ended" -> "ended"
                else -> status
            }
        val method: String get() = row.label
        val path: String get() = row.path
        val source: String get() = listOfNotNull(row.host, libraryName(entry.library)).joinToString(" · ")
        val time: String get() = row.time
        val timing: String get() = row.timing

        /** A socket message is a row of its own (the plugin's list does the same). */
        val isMessage: Boolean get() = entry is WsMessageEntry
        val arrow: String get() = if (row.kind == EntryKind.WS_OUT) "↑" else "↓"

        /** The payload on one line ("binary" for bytes). */
        val preview: String get() = row.preview.orEmpty()

        /** A message's second line: its socket and its size, "WS /v2 · 310 B". */
        val messageSource: String get() = listOfNotNull("WS " + row.path.substringBefore('?'), row.size).joinToString(" · ")

        /** What a rule or script did, in its own words ("delayed 1.5 s"); null when nothing touched the entry. */
        val changed: String? get() = entry.interventions.firstOrNull()?.let { first ->
            (first.description ?: first.scriptName ?: "scripted") + if (entry.interventions.size > 1) " +${entry.interventions.size - 1}" else ""
        }
    }

    data class State(
        val items: List<Item> = emptyList(),
        val search: String = "",
        val chips: Set<Chip> = emptySet(),
        val hasMore: Boolean = false,
        /** Entries the app holds (the page's coverage); null before the first answer. */
        val stored: Long? = null,
        val error: String? = null,
        /** What is wrong in the query line; nothing was asked for it. */
        val problem: String? = null,
        /** The answers come from the app's files, not from the running app. */
        val recorded: Boolean = false,
        val loaded: Boolean = false,
        /** The row "From your computer"; null when no computer ever synced a filter. */
        val saved: SavedChips.View? = null,
        /** Why the filters from the computer could not be read (the list is then shown without them). */
        val savedError: String? = null,
        /** What the app's history held and the device no longer does (size limit, or archived by a computer); null when nothing. */
        val gone: String? = null,
        /**
         * The whole run as the top bar counts it: taken from the first page read (of the run itself, apart, while something
         * filters the list). An exact count grows with what arrives; a lower bound stays as it was read.
         */
        val run: Run? = null,
        /** A filtered page is shown and the run behind it was never counted yet. */
        val counting: Boolean = false,
    ) {
        val filtered: Boolean get() = search.isNotBlank() || chips.isNotEmpty() || (saved?.onCount ?: 0) > 0

        /** The empty state proper: read, nothing filtering, nothing failed, and the app has made no request. */
        val noRequestsYet: Boolean get() = loaded && items.isEmpty() && !filtered && error == null && problem == null

        /** "3 requests"; "200 shown · more" when the app has more (it counts no matches, and its stored count includes socket messages). */
        val count: String
            get() = listOfNotNull(shown, gone).joinToString(" · ")

        private val shown: String
            get() = when {
                saved != null -> "${items.size}${if (hasMore) "+" else ""} shown" + (stored?.let { " · $it in the history" } ?: "") + " · ${saved.summary}"
                filtered || hasMore -> "${items.size} shown" + if (hasMore) " · more" else ""
                items.any { it.isMessage } -> "${items.size} rows"
                else -> if (items.size == 1) "1 request" else "${items.size} requests"
            }

        internal val whole: Run get() = run ?: Run(items.size, hasMore, items.any { it.isMessage })

        /** The run's number for the top bar, never the filter's: "3", "200+" while more follow; null until a page was read. */
        val total: String? get() = if (stored == null || counting) null else whole.let { "${it.size}${if (it.more) "+" else ""}" }

        /** The top bar's count: "3 requests", "200+ requests", "11 rows" with socket messages among them. */
        val headline: String?
            get() = when {
                total == null -> null
                whole.messages -> "$total rows"
                total == "1" -> "1 request"
                else -> "$total requests"
            }
    }

    /** How many rows the run has, as far as one page tells: [more] follow [size]. */
    data class Run(val size: Int, val more: Boolean, val messages: Boolean)

    @Volatile
    var state = State()
        private set

    /** Called after every change of [state], on whatever thread made it. */
    var onChange: () -> Unit = {}

    /** Chips chosen on screen, those whose read has begun, and those it answered. */
    private val asked = java.util.concurrent.atomic.AtomicInteger()
    private var taken = 0
    @Volatile private var answered = 0

    /** The line over the list: a chip just chosen says so until the app (or its files) answered; the rows are not yet its rows. */
    val countLine: String
        get() = when {
            asked.get() > answered -> "Filtering…"
            state.loaded -> state.count
            else -> "Reading…"
        }

    /**
     * A chip tapped, on the caller's thread: said at once, as the model's own thread may be waiting for an app that does not
     * answer. The returned task applies it and belongs on that thread.
     */
    fun choose(chip: Chip): () -> Unit {
        asked.incrementAndGet()
        onChange()
        return {
            synchronized(this) {
                taken++
                toggle(chip)
            }
        }
    }

    /** A search typed, on the caller's thread: said at once, as [choose] is; the returned task applies it (not when a later one superseded it). */
    fun typed(text: String): (current: Boolean) -> Unit {
        asked.incrementAndGet()
        onChange()
        return { current ->
            synchronized(this) {
                taken++
                if (current) setSearch(text)
            }
        }
    }

    private var cursor: String? = null
    private var feed: AutoCloseable? = null
    private var live = false
    /** The last [line] that could be read: what the app is asked while the typed one cannot be (as the plugin does). */
    private var applied: String? = null
    /** The search of that line: chips tapped later are asked with it. */
    private var appliedSearch = ""

    /** The query line the app is asked: chips first, then the search as typed; null when there is none. */
    fun line(): String? = line(state.search)

    private fun line(search: String): String? {
        val words = state.chips.sortedBy { it.ordinal }.map { it.word }
        return (words + listOfNotNull(search.takeIf { it.isNotBlank() })).joinToString(" ").ifEmpty { null }
    }

    /** What the app is asked: the computer's saved filters that are on, then the line last read; a key typed in the line wins over a saved one. */
    private fun queryLine(): String? {
        val typed = applied
        val words = saved?.applied().orEmpty()
        return if (words.isEmpty()) typed else SavedFilters.merge(words, typed).q
    }

    /** Turns one filter from the computer off or on on this phone only; asks the app again without or with it. */
    @Synchronized
    fun toggleSaved(word: String) {
        val s = saved ?: return
        s.toggle(word)
        state = state.copy(saved = s.view)
        refresh()
    }

    /** The list as read, with where its next page starts and the line it was read with. */
    class Listing(val state: State, val cursor: String?, val applied: String?, val appliedSearch: String)

    fun listing() = Listing(state, cursor, applied, appliedSearch)

    /**
     * The query and chips of the screen this one replaces, and the list it showed: the next read applies them and replaces the
     * list; under a query line that cannot be read it is asked with the line last read.
     */
    @Synchronized
    fun restore(search: String, chips: Set<Chip>, listing: Listing? = null) {
        state = (listing?.state ?: state).copy(search = search, chips = chips)
        cursor = listing?.cursor
        applied = listing?.applied
        appliedSearch = listing?.appliedSearch.orEmpty()
    }

    @Synchronized
    fun setSearch(text: String) {
        state = state.copy(search = text)
        // A search that cannot be read asks nothing: the problem is stated and the list goes on under the last line.
        val problem = problemOf(line()) ?: return refresh()
        state = state.copy(problem = problem, error = null)
        answered = taken
        onChange()
    }

    @Synchronized
    fun toggle(chip: Chip) {
        // HTTP and WebSocket are one choice of kind (the line takes one kind: word): turning one on turns the other off.
        val other = when (chip) { Chip.HTTP -> Chip.WEBSOCKET; Chip.WEBSOCKET -> Chip.HTTP; else -> null }
        state = state.copy(chips = if (chip in state.chips) state.chips - chip else state.chips + chip - setOfNotNull(other))
        refresh()
    }

    /** The first page again, newest first. What is shown stays when the call fails, with the failure stated. */
    @Synchronized
    fun refresh() = read(keep = 0)

    /** The same list read again, not a new one the person asked for: as many rows as were read, so the place in it stays. */
    @Synchronized
    fun reread() = read(keep = state.items.size.coerceAtMost(MAX_ROWS))

    private fun read(keep: Int) {
        lastRefreshAt = clock()
        pending.clear()
        saved?.let { it.loadIfNeeded(); state = state.copy(saved = it.view, savedError = it.error) }
        val problem = problemOf(line())
        if (problem == null) { applied = line(); appliedSearch = state.search }
        else line(appliedSearch).let { if (problemOf(it) == null) applied = it }
        try {
            // What the top bar counted before this read; kept while a filtered page waits for its own count.
            val before = if (state.total == null) null else state.whole
            val page = api.list(query(queryLine(), null))
            val entries = page.entries.toMutableList()
            var next = page.next
            while (next != null && entries.size < keep) {
                val more = api.list(query(queryLine(), next))
                entries += more.entries
                next = more.next
            }
            cursor = next
            val filtered = state.filtered
            state = state.copy(items = entries.distinctBy { it.id }.map(::item), hasMore = next != null, stored = page.coverage.stored.toLong(),
                error = null, problem = problem, recorded = api.recorded, loaded = true, gone = gone(page.coverage),
                run = if (filtered) before else runFrom(entries, next != null, page.coverage), counting = filtered && before == null)
            answered = taken
            // The list first: the top bar's count of the whole run is a second read, of its first page alone.
            if (filtered) {
                onChange()
                val first = api.list(query(null, null))
                state = state.copy(run = runFrom(first.entries, first.next != null, first.coverage), counting = false)
            }
        } catch (e: Exception) {
            state = state.copy(error = failure("read the list", e), problem = problem, recorded = api.recorded, loaded = true)
            answered = taken
        }
        onChange()
    }

    /** The sequence numbers of the run's entries counted in [State.run] while it is exact. */
    private val counted = java.util.BitSet()
    private var countedRun: String? = null

    private fun seqOf(id: String): Int? = id.substringAfterLast(':').toIntOrNull()

    /**
     * The run's count beside a first page of it ([entries], [more] behind them): the app's own ([Coverage.runEntries]),
     * so no search, lost feed or empty first page makes it a lower bound (D-439). Without it (an app that is not
     * running) the page is all there is to count.
     */
    private fun runFrom(entries: List<NetworkEntry>, more: Boolean, coverage: Coverage): Run {
        val total = coverage.runEntries
        val run = entries.firstOrNull()?.runId
        val messages = entries.any { it is WsMessageEntry } || (run == countedRun && state.run?.messages == true)
        counted.clear()
        countedRun = run
        if (total == null) {
            entries.forEach { e -> seqOf(e.id)?.let(counted::set) }
            return Run(entries.size, more, messages)
        }
        // The app's count holds everything up to the newest entry of this page.
        entries.mapNotNull { seqOf(it.id) }.maxOrNull()?.let { counted.set(0, it + 1) }
        return Run(total, false, messages)
    }

    /** The records of [records] not counted yet join a run that is counted whole. */
    private fun countNew(records: List<NetworkEntry>) {
        val run = state.run?.takeUnless { it.more } ?: return
        var new = 0
        var messages = false
        for (record in records) {
            val seq = seqOf(record.id) ?: continue
            if (record is LinkEntry || counted.get(seq) || (countedRun != null && record.runId != countedRun)) continue
            counted.set(seq)
            if (countedRun == null) countedRun = record.runId
            new++
            if (record is WsMessageEntry) messages = true
        }
        if (new > 0) state = state.copy(run = Run(run.size + new, false, run.messages || messages))
    }

    /** The next page after the last row; nothing is asked when there is no more. */
    @Synchronized
    fun loadMore() {
        val before = cursor ?: return
        if (!state.hasMore) return
        try {
            val page = api.list(query(queryLine(), before))
            cursor = page.next
            val known = state.items.map { it.id }.toSet()
            val items = state.items + page.entries.filter { it.id !in known }.map(::item)
            // Read to the end with nothing filtering, the run is counted whole.
            val run = if (!state.filtered && page.next == null) runFrom(items.map { it.entry }, false, page.coverage) else state.run
            state = state.copy(items = items, hasMore = page.next != null, error = null, run = run)
        } catch (e: Exception) {
            state = state.copy(error = failure("read more", e))
        }
        onChange()
    }

    /** Follows the app's feed: new requests appear on top, updates replace their row. Nothing to follow when recorded. */
    @Synchronized
    fun startLive() {
        live = true
        saved?.listen { changed ->
            post {
                synchronized(this) { state = state.copy(saved = saved.view, savedError = saved.error) }
                if (live) if (changed) reread() else onChange()
            }
        }
        openFeed()
        // The feed starts from now: what was written between the list's read and the feed opening comes with this read.
        if (feed != null) reread() else followLater()
    }

    private var followQueued = false

    /**
     * No feed from a running app (it refuses one while it reads its history after a start): the list is read again and the
     * feed asked for again, until it opens. Without this the list stayed as it was first read.
     */
    private fun followLater() {
        if (followQueued || !live || api.recorded) return
        followQueued = true
        later(FEED_RETRY_MS) { post { followAgain() } }
    }

    @Synchronized
    private fun followAgain() {
        followQueued = false
        if (!live || feed != null) return
        openFeed()
        reread()
        if (feed == null) followLater()
    }

    @Synchronized
    fun stopLive() {
        live = false
        saved?.close()
        feed?.let { runCatching { it.close() } }
        feed = null
    }

    private fun openFeed() {
        feed?.let { runCatching { it.close() } }
        feed = null
        if (!live) return
        feed = try {
            api.openFeed(object : FeedListener {
                override fun onBatch(batch: FeedBatch) = post { this@NetworkListModel.onFeed(batch.records) }
                override fun onEnded(ended: FeedEnded) = post { this@NetworkListModel.feedEnded() }
            })
        } catch (e: Exception) {
            state = state.copy(error = failure("follow the app", e))
            onChange()
            null
        }
    }

    /** Records the app wrote that a search has not been asked about yet (D-432). */
    private val pending = LinkedHashSet<String>()

    /** Records the app wrote: unfiltered, they join the list here; with a search the sidekick is asked about them, not guessed. */
    @Synchronized
    fun onFeed(records: List<NetworkEntry>) {
        if (records.isEmpty()) return
        val shownRun = state.run
        countNew(records)
        if (state.filtered) {
            records.forEach { if (it.id.isNotEmpty()) pending += it.id }
            if (state.run != shownRun) onChange()
            refreshSoon()
            return
        }
        val items = state.items.toMutableList()
        var changed = state.run != shownRun
        val added = records.count { r -> r.id.isNotEmpty() && state.items.none { it.id == r.id } }
        for (record in records) if (record.id.isNotEmpty() && join(items, record.summary())) changed = true
        if (!changed) return
        show(items, state.stored?.plus(added))
    }

    /** [entry]'s row replaces its old one, else stands at its place by time; older than what is loaded, it comes with its page. */
    private fun join(items: MutableList<Item>, entry: NetworkEntry): Boolean {
        val at = items.indexOfFirst { it.id == entry.id }
        if (at >= 0) { items[at] = item(entry); return true }
        val position = items.indexOfFirst { it.entry.timeMs < entry.timeMs }
        when {
            position >= 0 -> items.add(position, item(entry))
            !state.hasMore -> items.add(item(entry))
            else -> return false
        }
        return true
    }

    private fun show(items: MutableList<Item>, stored: Long?) {
        val dropped = items.size > MAX_ROWS
        while (items.size > MAX_ROWS) items.removeAt(items.size - 1)
        state = state.copy(items = items, hasMore = state.hasMore || dropped, stored = stored)
        if (dropped) cursor = items.last().id
        onChange()
    }

    /**
     * With a search on: the sidekick decides over the records written since it was last asked, so a search left open costs
     * what the new traffic costs and not a walk of the run (D-432). The list is read again when that cannot be asked.
     */
    @Synchronized
    private fun matchPending() {
        val ids = pending.toList()
        pending.clear()
        if (!state.loaded || state.error != null || ids.size > MAX_ROWS) return reread()
        if (ids.isEmpty()) return
        lastRefreshAt = clock()
        try {
            val pages = ids.chunked(NetworkQuery.MAX_LIMIT).map { api.among(query(queryLine(), null).copy(limit = it.size), it) }
            val kept = pages.flatMap { it.entries }
            val matching = kept.mapTo(HashSet()) { it.id }
            val asked = ids.toHashSet()
            val items = state.items.toMutableList()
            var changed = items.removeAll { it.id in asked && it.id !in matching }
            for (entry in kept) if (join(items, entry)) changed = true
            val coverage = pages.last().coverage
            coverage.runEntries?.let { total ->
                val run = Run(total, false, state.run?.messages == true)
                if (run != state.run) { state = state.copy(run = run); changed = true }
            }
            val gone = gone(coverage)
            if (changed || gone != state.gone || coverage.stored.toLong() != state.stored) {
                state = state.copy(gone = gone)
                show(items, coverage.stored.toLong())
            }
        } catch (e: Exception) {
            state = state.copy(error = failure("read the list", e))
            onChange()
        }
    }

    private var refreshQueued = false
    private var lastRefreshAt = 0L

    /**
     * A live record with a search on: the sidekick is asked, but one question at a time and not sooner than [REFRESH_GAP_MS] after the last. A busy
     * socket wrote ten records a second; a read per record filled the one worker's queue and every other call (an entry, the ViewModels) waited behind it.
     */
    private fun refreshSoon() {
        if (refreshQueued) return
        refreshQueued = true
        val wait = (REFRESH_GAP_MS - (clock() - lastRefreshAt)).coerceIn(0, REFRESH_GAP_MS)
        later(wait) {
            post {
                synchronized(this) { refreshQueued = false }
                if (synchronized(this) { live }) matchPending()
            }
        }
    }

    @Synchronized
    private fun feedEnded() {
        reread()
        openFeed()
        if (feed == null) followLater()
    }

    /** A row for an entry the list does not hold (a message's connection, opened from its link). */
    fun itemFor(entry: NetworkEntry): Item = item(entry.summary())

    private fun item(entry: NetworkEntry) = Item(entry) { EntryRows.of(DtaJson.encodeToJsonElement(NetworkEntry.serializer(), entry).jsonObject, zone) }

    private fun query(line: String?, before: String?) =
        NetworkQuery(filter = NetworkFilter(kinds = listOf(WireKind.HTTP, WireKind.WS_CONNECTION, WireKind.WS_MESSAGE), runs = RunScope.CURRENT), limit = pageSize, before = before, q = line)

    /** The plugin's and the CLI's words for an evicted history ("N older entries evicted"), and the phone's side of "kept on this computer only". */
    private fun gone(coverage: Coverage): String? {
        fun entries(n: Int, adjective: String = "") = "$n $adjective${if (n == 1) "entry" else "entries"}"
        val evicted = coverage.evicted.takeIf { it > 0 }?.let { "${entries(it, "older ")} evicted" }
        val archived = coverage.archivedOnly?.values?.sum()?.takeIf { it > 0 }?.let { "${entries(it)} kept on your computer only" }
        val unread = coverage.notSearched?.firstOrNull { it.endsWith(io.yamsergey.dta.sidecar.link.RecordedNetworkApi.NOT_READ) }
        return listOfNotNull(evicted, archived, unread).joinToString(" · ").ifEmpty { null }
    }

    private fun problemOf(line: String?): String? {
        val text = line ?: return null
        val parsed = QueryLine.parse(text)
        return parsed.problems.firstOrNull()?.let {
            // Most messages begin with the word they are about ("status: needs a value"): said once, as the CLI's line does.
            val word = text.substring(it.start, it.end)
            if (it.message.startsWith(word)) it.message else "$word: ${it.message}"
        }
    }

    companion object {
        const val PAGE = 200

        /** Rows kept in memory: a busy socket writes thousands of rows; the oldest go, and "more" reads them again from the app. */
        const val MAX_ROWS = 3_000

        /** Live records with a search on re-read the list at most this often. */
        const val REFRESH_GAP_MS = 1_000L

        /** A feed the app refused is asked for again this much later, with a read of the list. */
        const val FEED_RETRY_MS = 2_000L

        /** "okhttp3" reads as "okhttp"; the socket libraries keep their names. */
        fun libraryName(library: String): String = library.removeSuffix("3").removeSuffix("-ws").ifEmpty { library }

        fun failure(what: String, e: Exception): String = "Couldn't $what: ${e.message ?: e.javaClass.simpleName}"
    }
}
