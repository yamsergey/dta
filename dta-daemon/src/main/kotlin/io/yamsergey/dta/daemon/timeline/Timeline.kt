package io.yamsergey.dta.daemon.timeline

import io.yamsergey.dta.protocol.answers.Omitted
import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import io.yamsergey.dta.protocol.timeline.GapClass
import io.yamsergey.dta.protocol.timeline.Kinds
import io.yamsergey.dta.protocol.timeline.SourceStatus
import io.yamsergey.dta.protocol.timeline.Sources
import io.yamsergey.dta.protocol.timeline.TimelineBoundsInfo
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import io.yamsergey.dta.protocol.timeline.TimelinePage
import io.yamsergey.dta.protocol.timeline.TimelineRead
import io.yamsergey.dta.protocol.ui.UiEvent
import io.yamsergey.dta.protocol.ui.UiEventKind
import io.yamsergey.dta.protocol.ui.UiSource
import io.yamsergey.dta.protocol.ui.WindowRef
import java.util.IdentityHashMap

/**
 * One app's timeline on the host (features 015/016, research R1): what the app's sidekick
 * recorded from every source, caught up by seq and kept across reconnections and process
 * deaths, within [bound] events. Readers hold their own cursors (`<session>:<hostSeq>`);
 * reading never consumes. Losses — the app's ring overflowing, old events evicted here, a
 * cursor from another timeline — are gaps in place (constitution III). The facets the events
 * change are kept in [facets], apart from eviction.
 */
class Timeline(
    private val session: String,
    private val bound: Int = BOUND,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Kept(val hostSeq: Long, val event: TimelineEvent)

    private val kept = ArrayDeque<Kept>()
    private var hostSeq = 0L
    private var epoch: Long? = null
    private var lastSeq = 0L
    private var lostAt: Long? = null
    private var endedRecorded = false

    val facets = FacetTable()

    /** The sources the app reported last; empty until it was read. */
    @Volatile
    var sources: List<SourceStatus> = emptyList()

    /** The app process the timeline follows (its sidekick's epoch), null before the first read. */
    @get:Synchronized
    val followedEpoch: Long? get() = epoch

    /** The app's seq to read after, for the epoch the timeline follows (0 for a new one). */
    @get:Synchronized
    val afterSeq: Long get() = lastSeq

    /** Takes in a catch-up read from the app. */
    @Synchronized
    fun ingest(read: TimelineRead) {
        if (read.sources.isNotEmpty()) sources = read.sources
        if (read.epoch == 0L) return
        if (epoch != read.epoch) {
            if (epoch != null && !endedRecorded) appendEnd(lostAt ?: clock())
            epoch = read.epoch
            lastSeq = 0
            endedRecorded = false
        }
        lostAt = null
        val fresh = read.events.filter { it.seq > lastSeq }
        val firstSeq = fresh.firstOrNull()?.seq
        if (read.dropped > 0 && firstSeq != null && firstSeq > lastSeq + 1) {
            appendGap(read.dropped, "${DegradationCodes.UI_EVENTS_DROPPED}: ${read.dropped} events lost in the app's buffer before DTA read them")
        }
        fresh.forEach(::append)
        facets.seed(read.epoch, read.facets)
    }

    /** Takes in a live event; false when it does not follow the last one (catch up instead). */
    @Synchronized
    fun pushed(event: TimelineEvent): Boolean {
        val eventEpoch = event.id.substringBefore(':').toLongOrNull() ?: return false
        if (eventEpoch != epoch || event.seq != lastSeq + 1) return false
        lostAt = null
        append(event)
        return true
    }

    /** The link to the app went away; if the process turns out to have ended, that is when. */
    @Synchronized
    fun connectionLost() {
        if (lostAt == null) lostAt = clock()
    }

    /** The app's process is gone (its link was lost and it no longer runs). */
    @Synchronized
    fun processEnded() {
        if (epoch == null || endedRecorded) return
        appendEnd(lostAt ?: clock())
    }

    /** A window that is not the app's, seen by the host (015 US5); returns the event's id. */
    @Synchronized
    fun hostWindow(appeared: Boolean, window: WindowRef, at: Long, durationMs: Long?, appearedId: String?): String {
        val id = "host:${hostSeq + 1}"
        val kind = if (appeared) UiEventKind.WINDOW_APPEARED else UiEventKind.WINDOW_DISAPPEARED
        val ui = UiEvent(id, 0, 0, at, kind, UiSource.SCREEN_WINDOW, window = window, durationMs = durationMs, appearedId = appearedId)
        keep(
            TimelineEvent(
                id, 0, monoMs = 0, wallMs = at, source = Sources.UI,
                kind = Kinds.ui(UiEventKind.serializer().descriptor.getElementName(kind.ordinal)), ui = ui,
            ),
        )
        return id
    }

    /** A cursor after everything kept: what an agent reads from on its first call. */
    @Synchronized
    fun end(): String = "$session:$hostSeq"

    /** Every kept event, oldest first (all processes). */
    @Synchronized
    fun kept(): List<TimelineEvent> = kept.map { it.event }

    /** The kept events of the process the timeline follows now. */
    @Synchronized
    fun currentEpochEvents(): List<TimelineEvent> {
        val prefix = "${epoch ?: return emptyList()}:"
        return kept.map { it.event }.filter { it.id.startsWith(prefix) }
    }

    /** True when events of the followed process were evicted (its oldest seq is not 1). */
    @Synchronized
    fun currentEpochPartial(): Boolean = currentEpochEvents().firstOrNull()?.let { it.seq > 1 } ?: (lastSeq > 0)

    /**
     * One page after [since]. A [kinds] list that does not name `timeline/gap` leaves pause gaps out (077 R6, R13.3): they
     * are counted into [TimelinePage.gapsOmitted] per cause and gap source, over the range the page covers; loss gaps and
     * process ends always come. With [spans] (an agent's or the command line's read, R13.4) consecutive pause gaps of one
     * cause and gap source come as one event with its `gap` (from, to, count) and the first one's id.
     */
    @Synchronized
    fun page(
        since: String?,
        limit: Int,
        sinceMs: Long? = null,
        sources: Set<String> = emptySet(),
        kinds: Set<String> = emptySet(),
        spans: Boolean = false,
    ): TimelinePage {
        val oldest = kept.firstOrNull()?.hostSeq ?: (hostSeq + 1)
        val (after, gap) = when {
            since == null -> 0L to null
            since.substringBefore(':') != session ->
                0L to "${DegradationCodes.UI_HISTORY_EVICTED}: the cursor belongs to an earlier timeline (DTA restarted); reading from the oldest kept event"
            else -> {
                val at = since.substringAfter(':').toLongOrNull() ?: 0L
                at to if (at < oldest - 1) "${DegradationCodes.UI_HISTORY_EVICTED}: ${oldest - 1 - at} events were dropped from this computer's timeline before this read" else null
            }
        }
        val scanned = kept.filter { it.hostSeq > after }
        val groups = if (spans) GapSpans.group(scanned.map { it.event }) else null
        val seqOf = IdentityHashMap<TimelineEvent, Long>().also { m -> scanned.forEach { m[it.event] = it.hostSeq } }
        fun pass(e: TimelineEvent) = matches(e, sinceMs, sources, kinds)
        // [firstSeq]: where the entry sits in the stream (a span sits at its first member); its Kept's hostSeq is its cursor (a span's last member).
        val matching = ArrayList<Pair<Long, Kept>>()
        for (k in scanned) {
            if (!pass(k.event)) continue
            val group = groups?.get(k.event)
            if (group == null) { matching += k.hostSeq to k; continue }
            // A span is one event at its first member's place; its cursor is its last member, so the rest is not read twice.
            if (group.first(::pass) === k.event) {
                val live = group.filter(::pass)
                matching += k.hostSeq to Kept(seqOf.getValue(live.last()), GapSpans.merged(live))
            }
        }
        // D-218 (FR-007): the cursor is the highest hostSeq on the page, so the page does not end inside a span: an entry that sits
        // at or before the cursor (a touch between two members, another span begun inside this one) comes on this page, else the next
        // read, from after the cursor, would never see it.
        var count = minOf(limit, matching.size)
        var cursor = matching.take(count).maxOfOrNull { it.second.hostSeq } ?: 0L
        while (count < matching.size && matching[count].first <= cursor) { cursor = maxOf(cursor, matching[count].second.hostSeq); count++ }
        val page = matching.take(count).map { it.second }
        val covered = if (matching.size > page.size) cursor else Long.MAX_VALUE
        val omitted = omitted(scanned, covered, sinceMs, kinds)
        val events = buildList {
            gap?.let { add(synthetic(Kinds.GAP, clock(), it)) }
            page.forEach { add(it.event) }
        }
        val next = page.takeIf { it.isNotEmpty() }?.let { cursor } ?: maxOf(after, if (gap != null) oldest - 1 else after).coerceAtMost(hostSeq)
        return TimelinePage(
            events,
            "$session:${if (page.isEmpty() && matching.isEmpty()) hostSeq else next}",
            more = matching.size > page.size,
            moreCount = (matching.size - page.size).takeIf { it > 0 },
            sources = this.sources,
            bounds = TimelineBoundsInfo(hostBound = bound),
            gapsOmitted = omitted,
            how = if (omitted.isEmpty()) null else Omitted.of(omitted)?.how,
            note = nothingMatched(scanned.size, since, sources, kinds, matching.none { it.second.event.source != Sources.TIMELINE }),
        )
    }

    /** D-216: filters given and no event of the app matched them (loss gaps and process ends come whatever the filter): say so, and what was searched. */
    private fun nothingMatched(scanned: Int, since: String?, sources: Set<String>, kinds: Set<String>, none: Boolean): String? {
        if (!none || (sources.isEmpty() && kinds.isEmpty())) return null
        val what = listOfNotNull(
            kinds.takeIf { it.isNotEmpty() }?.let { "kinds ${it.joinToString(", ")}" },
            sources.takeIf { it.isNotEmpty() }?.let { "sources ${it.joinToString(", ")}" },
        ).joinToString(" and ")
        return "nothing matched $what among the $scanned events read${if (since != null) " after cursor $since" else " from the start of the kept timeline"}; timeline.events without those filters lists every event"
    }

    /** The pause gaps in [scanned] up to [covered] that [kinds] leaves out, counted per cause and gap source. */
    private fun omitted(scanned: List<Kept>, covered: Long, sinceMs: Long?, kinds: Set<String>): List<OmittedItem> {
        if (!excludesPause(kinds)) return emptyList()
        val counts = LinkedHashMap<Pair<String, String>, Int>()
        for (k in scanned) {
            if (k.hostSeq > covered) break
            val e = k.event
            if (GapClass.of(e) != GapClass.PAUSE || (sinceMs != null && e.wallMs < sinceMs)) continue
            counts.merge((GapClass.causeOf(e) ?: "") to (e.gapSource ?: Sources.TIMELINE), 1, Int::plus)
        }
        return counts.map { (key, n) -> OmittedItem.gaps(key.first, key.second, n) }
    }

    private fun matches(e: TimelineEvent, sinceMs: Long?, sources: Set<String>, kinds: Set<String>): Boolean {
        if (sinceMs != null && e.wallMs < sinceMs) return false
        if (e.source == Sources.TIMELINE) return !(excludesPause(kinds) && GapClass.of(e) == GapClass.PAUSE)
        if (sources.isNotEmpty() && e.source !in sources) return false
        return kinds.isEmpty() || e.kind in kinds
    }

    /** R13.3: naming kinds without `timeline/gap` leaves pause gaps out; no kinds, or the gap kind named, leaves them in. */
    private fun excludesPause(kinds: Set<String>) = kinds.isNotEmpty() && Kinds.GAP !in kinds

    private fun append(event: TimelineEvent) {
        lastSeq = maxOf(lastSeq, event.seq)
        keep(event)
        facets.apply(event)
    }

    private fun keep(event: TimelineEvent) {
        kept.addLast(Kept(++hostSeq, event))
        while (kept.size > bound) kept.removeFirst()
    }

    private fun appendGap(count: Int, reason: String) {
        keep(synthetic(Kinds.GAP, clock(), reason).copy(gapCount = count))
    }

    private fun appendEnd(at: Long) {
        endedRecorded = true
        keep(synthetic(Kinds.PROCESS_ENDED, at, null))
        facets.processEnded(at)
    }

    private fun synthetic(kind: String, at: Long, reason: String?) = TimelineEvent(
        id = "host:${hostSeq + 1}",
        seq = 0,
        monoMs = 0,
        wallMs = at,
        source = Sources.TIMELINE,
        kind = kind,
        completeness = listOfNotNull(reason?.let { DegradationMarker("timeline", it) }),
    )

    companion object {
        const val BOUND = 10_000
    }
}
