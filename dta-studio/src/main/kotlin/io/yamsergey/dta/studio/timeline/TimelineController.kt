package io.yamsergey.dta.studio.timeline

import io.yamsergey.dta.client.DaemonClient
import io.yamsergey.dta.present.context.Connection
import io.yamsergey.dta.present.timeline.ChainView
import io.yamsergey.dta.present.timeline.SequenceView
import io.yamsergey.dta.present.timeline.TimelineChange
import io.yamsergey.dta.present.timeline.TimelineFilter
import io.yamsergey.dta.present.timeline.TimelineSavedBar
import io.yamsergey.dta.present.timeline.TimelineView
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.timeline.CauseChain
import io.yamsergey.dta.protocol.timeline.CurrentState
import io.yamsergey.dta.protocol.timeline.SequencePage
import io.yamsergey.dta.protocol.timeline.Kinds
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import io.yamsergey.dta.protocol.timeline.TimelineHidden
import io.yamsergey.dta.protocol.timeline.TimelinePage
import io.yamsergey.dta.studio.ContextController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Everything the Timeline tab shows (feature 017). */
data class TimelineTabState(
    val device: String? = null,
    val app: String? = null,
    val view: TimelineView = TimelineView(),
    /** The selected event's chain, from `timeline.causes`. */
    val chain: ChainView = ChainView.EMPTY,
    /** Inferred links asked for (the toolbar's toggle; off by default). */
    val inferred: Boolean = false,
    /** The chain shown was asked for with inferred links. */
    val chainInferred: Boolean = false,
    val chainError: String? = null,
    val loading: Boolean = false,
    val watching: Boolean = false,
    val error: String? = null,
    /** Feature 048: the Sequence view is the one shown (else the list). */
    val showSequence: Boolean = true,
    val sequence: SequenceView = SequenceView(),
    val sequenceError: String? = null,
    /** Feature 049: why the last thing asked of a flow was refused. */
    val flowError: String? = null,
    /** Feature 065: this tab shows what Network's saved filters hide (they stay saved). */
    val showHidden: Boolean = false,
    /** Feature 065: the List's last `timeline.hidden` answer. */
    val listSaved: io.yamsergey.dta.protocol.network.SavedFiltersApplied? = null,
    /** Feature 065: why removing a saved filter failed. */
    val savedError: String? = null,
) {
    /** Feature 065: Network's saved filters over the List, counted in its own rows. */
    val listBar: TimelineSavedBar
        get() = TimelineSavedBar.of(listSaved, showHidden, hiddenRows = view.hiddenRows, notJudgedRows = view.notJudgedRows)

    /** Feature 065: Network's saved filters over the Sequence, as its page says. */
    val sequenceBar: TimelineSavedBar get() = TimelineSavedBar.of(sequence.page?.saved, showHidden)
}

/**
 * The Timeline tab's source (feature 017, research R1, R4): `timeline.watch` first, then every
 * kept event paged in with `timeline.events`; `state.current` for the sources and facets; for the
 * selected event, `timeline.causes` in both directions. A device or app change starts over.
 * The tab only reduces and draws; causes are never decided here.
 */
class TimelineController(
    private val context: ContextController,
    private val scope: CoroutineScope,
    /** Feature 080: the Timeline switch. While it is off nothing is requested from the daemon for the Timeline. */
    enabled: Boolean = true,
) {
    private val mutable = MutableStateFlow(TimelineTabState())
    val state: StateFlow<TimelineTabState> = mutable.asStateFlow()
    private var source: Job? = null
    private var chainJob: Job? = null
    @Volatile private var active = false
    @Volatile private var enabled = enabled

    @Volatile private var lastTarget: Target? = null

    init {
        scope.launch {
            context.state
                .map { Target(it.device, it.app, it.connection != Connection.NO_DTA, it.generation, context.client) }
                .distinctUntilChanged()
                .collect { lastTarget = it; reload(it) }
        }
    }

    private data class Target(val device: String?, val app: String?, val hasDta: Boolean, val generation: Int, val client: DaemonClient?)

    /** Feature 080: the switch changed; on starts reading for the current target, off stops watching and drops what was read. */
    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        lastTarget?.let { reload(it) }
    }

    /** The tab is shown: the current state is refreshed while it is. */
    fun setActive(on: Boolean) {
        active = on
    }

    fun setShowSequence(on: Boolean) {
        mutable.update { it.copy(showSequence = on) }
        if (on) refreshSequence() else context.client?.let { c -> scope.launch { runCatching { readHidden(c) } } }
    }

    /** Feature 048: anything done to the Sequence view; a change of what is read is read at once. */
    fun sequence(change: (SequenceView) -> SequenceView) {
        val before = mutable.value.sequence
        mutable.update { it.copy(sequence = change(it.sequence)) }
        val now = mutable.value.sequence
        if (before.query != now.query || before.startMs != now.startMs || before.paused != now.paused) refreshSequence()
    }

    /** Feature 049: flows are the daemon's; each answer is read back through the sequence. */
    fun startFlow(name: String?) = flowCall("timeline.flow.start", name?.takeIf { it.isNotBlank() }?.let { mapOf("name" to JsonPrimitive(it)) }.orEmpty())

    fun endFlow() = flowCall("timeline.flow.end")

    fun renameFlow(id: String, name: String) = flowCall("timeline.flow.rename", mapOf("flow" to JsonPrimitive(id), "name" to JsonPrimitive(name)))

    fun removeFlow(id: String) = flowCall("timeline.flow.remove", mapOf("flow" to JsonPrimitive(id)))

    private fun flowCall(operation: String, params: Map<String, JsonPrimitive> = emptyMap()) {
        val client = context.client ?: return
        scope.launch {
            try {
                client.call(operation, JsonObject(target(mutable.value) + params))
                mutable.update { it.copy(flowError = null) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(flowError = e.message ?: e.javaClass.simpleName) }
            }
            runCatching { readSequence(client) }
        }
    }

    private fun refreshSequence() {
        val client = context.client ?: return
        scope.launch { runCatching { readSequence(client) } }
    }

    /** Feature 065, Show them / Hide them again: both views, the chain too; the filters stay saved. */
    fun setShowHidden(on: Boolean) {
        mutable.update { it.copy(showHidden = on, view = it.view.reduce(TimelineChange.ShowHidden(on))) }
        val client = context.client ?: return
        scope.launch {
            runCatching { readSequence(client) }
            runCatching { readHidden(client) }
        }
        loadChain()
    }

    /** Feature 065: × on a chip removes the filter from Network's saved set (one set). */
    fun removeSaved(word: String) {
        val client = context.client ?: return
        scope.launch {
            try {
                client.call("network.filters.remove", JsonObject(target(mutable.value) + ("word" to JsonPrimitive(word))))
                mutable.update { it.copy(savedError = null) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(savedError = "$word could not be removed: ${e.message ?: e.javaClass.simpleName}") }
            }
            runCatching { readSequence(client) }
            runCatching { readHidden(client) }
            loadChain()
        }
    }

    /** Feature 065: which network entries the List leaves out now (it keeps every event itself). */
    /** D-126: the number of the latest read of each kind: an answer of an earlier read, coming after a later one's, is not shown. */
    private val hiddenReads = java.util.concurrent.atomic.AtomicLong()
    private val sequenceReads = java.util.concurrent.atomic.AtomicLong()

    private suspend fun readHidden(client: DaemonClient) {
        val mine = hiddenReads.incrementAndGet()
        val params = target(mutable.value) + ("ignoreSavedFilters" to JsonPrimitive(mutable.value.showHidden))
        val h = DtaJson.decodeFromJsonElement(TimelineHidden.serializer(), client.call("timeline.hidden", JsonObject(params)).result)
        if (hiddenReads.get() != mine) return
        mutable.update {
            it.copy(listSaved = h.saved, view = it.view.reduce(TimelineChange.Hidden(h.hidden.toSet(), h.notJudged.toSet())))
        }
    }

    private suspend fun readSequence(client: DaemonClient) {
        val mine = sequenceReads.incrementAndGet()
        val view = mutable.value.sequence
        val query = view.query.trim()
        val params = reads(mutable.value) + buildMap {
            put("limit", JsonPrimitive(SEQUENCE))
            put("ignoreSavedFilters", JsonPrimitive(mutable.value.showHidden))
            if (query.isNotEmpty()) put("q", JsonPrimitive(query))
            view.startMs?.let { put("sinceMs", JsonPrimitive(it)) }
        }
        try {
            val page = DtaJson.decodeFromJsonElement(SequencePage.serializer(), client.call("timeline.sequence", JsonObject(params)).result)
            if (sequenceReads.get() != mine) return
            mutable.update { it.copy(sequence = it.sequence.receive(page, query), sequenceError = null) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // D-156b: a read that failed because the daemon is going away is the tab's error, not a long one of the sequence's
            if (context.client != null) mutable.update { it.copy(sequenceError = e.message ?: e.javaClass.simpleName) }
        }
    }

    fun change(change: TimelineChange) = mutable.update { it.copy(view = it.view.reduce(change)) }

    fun setFilter(filter: TimelineFilter) = change(TimelineChange.Filter(filter))

    fun select(id: String?) {
        change(TimelineChange.Select(id))
        loadChain()
    }

    fun setInferred(on: Boolean) {
        mutable.update { it.copy(inferred = on) }
        loadChain()
    }

    private fun loadChain() {
        chainJob?.cancel()
        val s = mutable.value
        val id = s.view.selectedId
        val client = context.client
        if (id == null || client == null) {
            mutable.update { it.copy(chain = ChainView.EMPTY, chainError = null) }
            return
        }
        chainJob = scope.launch {
            try {
                fun params(direction: String) = JsonObject(
                    reads(s) + mapOf(
                        "event" to JsonPrimitive(id), "direction" to JsonPrimitive(direction), "inferred" to JsonPrimitive(s.inferred),
                        "ignoreSavedFilters" to JsonPrimitive(s.showHidden),
                    ),
                )
                val causes = DtaJson.decodeFromJsonElement(CauseChain.serializer(), client.call("timeline.causes", params("causes")).result)
                val effects = DtaJson.decodeFromJsonElement(CauseChain.serializer(), client.call("timeline.causes", params("effects")).result)
                mutable.update {
                    if (it.view.selectedId != id) it else it.copy(chain = ChainView.of(causes, effects), chainInferred = s.inferred, chainError = null)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(chain = ChainView.EMPTY, chainError = "The chain of $id could not be read: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    private fun reload(target: Target) {
        source?.cancel()
        chainJob?.cancel()
        val moved = mutable.value.device != target.device || mutable.value.app != target.app
        mutable.update {
            val base = if (moved) TimelineTabState(inferred = it.inferred, showSequence = it.showSequence) else it
            base.copy(device = target.device, app = target.app, watching = false, error = null)
        }
        val client = target.client ?: run {
            // D-156 (017 FR-014, as the Network tab since D-083): no daemon, nothing is watched, and what the list showed is no longer live:
            // it is cleared and the tab says why, in the shared banner's words (the error is left for the daemon's return to clear).
            mutable.update {
                it.copy(
                    view = io.yamsergey.dta.present.timeline.TimelineView(), chain = ChainView.EMPTY, loading = false, watching = false,
                    // D-156b: the Sequence view's page is stale too; its read has no error of its own (the tab's error says why)
                    sequence = it.sequence.copy(page = null, incoming = null), sequenceError = null,
                    error = context.state.value.banner?.text ?: "The DTA daemon is not connected: the timeline cannot be read.",
                )
            }
            return
        }
        if (target.device == null || target.app == null || !target.hasDta) return
        if (!enabled) {
            // Feature 080: off, nothing is subscribed or read; what an earlier read left is dropped.
            mutable.update {
                it.copy(view = io.yamsergey.dta.present.timeline.TimelineView(), chain = ChainView.EMPTY, loading = false, watching = false, sequence = it.sequence.copy(page = null, incoming = null), sequenceError = null)
            }
            return
        }
        source = scope.launch {
            val me = coroutineContext[Job]
            mutable.update { it.copy(loading = true) }
            val refresher = launch {
                while (isActive) {
                    delay(STATE_EVERY_MS)
                    if (active) runCatching { readState(client) }
                }
            }
            val sequence = launch {
                while (isActive) {
                    if (active && mutable.value.showSequence) readSequence(client)
                    delay(SEQUENCE_EVERY_MS)
                }
            }
            // Feature 065: the List follows live events itself; the daemon says which it hides.
            val hidden = launch {
                while (isActive) {
                    if (active && !mutable.value.showSequence) runCatching { readHidden(client) }
                    delay(HIDDEN_EVERY_MS)
                }
            }
            try {
                client.timelineEvents(JsonObject(reads(mutable.value) + ("history" to JsonPrimitive("none")) + ("ignoreSavedFilters" to JsonPrimitive(true)))).collect { data ->
                    if (data["selection"] != null) {
                        // Subscribed first, then paged: nothing between the two is missed; overlap merges by id.
                        pageAll(client)
                        readState(client)
                        mutable.update { it.copy(loading = false, watching = true) }
                    } else {
                        val event = data["event"]?.jsonObject ?: return@collect
                        val e = DtaJson.decodeFromJsonElement(TimelineEvent.serializer(), event)
                        change(TimelineChange.Arrived(e))
                        if (e.kind == Kinds.PROCESS_ENDED) runCatching { readState(client) }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
            } finally {
                refresher.cancel()
                sequence.cancel()
                hidden.cancel()
                // D-115: only the subscription the tab still holds clears it (see NetworkController): a replaced job's cleanup,
                // run late by the pool, must not clear the new one's watching.
                if (source === me || source == null) mutable.update { it.copy(loading = false, watching = false) }
            }
        }
    }

    private suspend fun pageAll(client: DaemonClient) {
        var since: String? = null
        while (true) {
            val params = reads(mutable.value) + listOfNotNull(since?.let { "since" to JsonPrimitive(it) }, "limit" to JsonPrimitive(PAGE), "ignoreSavedFilters" to JsonPrimitive(true)).toMap()
            val page = DtaJson.decodeFromJsonElement(TimelinePage.serializer(), client.call("timeline.events", JsonObject(params)).result)
            change(TimelineChange.Loaded(page.events))
            if (page.sources.isNotEmpty()) change(TimelineChange.Sources(page.sources))
            if (!page.more || page.next == since) return
            since = page.next
        }
    }

    private val stateReads = java.util.concurrent.atomic.AtomicLong()

    private suspend fun readState(client: DaemonClient) {
        val mine = stateReads.incrementAndGet()
        val state = DtaJson.decodeFromJsonElement(CurrentState.serializer(), client.call("state.current", JsonObject(reads(mutable.value))).result)
        if (stateReads.get() != mine) return
        change(TimelineChange.State(state.facets))
        if (state.sources.isNotEmpty()) change(TimelineChange.Sources(state.sources))
    }

    private fun target(s: TimelineTabState) =
        listOfNotNull(s.device?.let { "device" to JsonPrimitive(it) }, s.app?.let { "app" to JsonPrimitive(it) }).toMap()

    /** What reads the timeline and the state: with redact while Network's Redact Secrets is on. */
    private fun reads(s: TimelineTabState) = target(s)

    companion object {
        const val PAGE = 500
        const val STATE_EVERY_MS = 5_000L
        const val SEQUENCE = 2_000
        const val SEQUENCE_EVERY_MS = 1_500L
        const val HIDDEN_EVERY_MS = 2_000L
    }
}
