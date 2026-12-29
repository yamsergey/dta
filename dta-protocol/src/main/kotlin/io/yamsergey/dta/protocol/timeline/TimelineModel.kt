package io.yamsergey.dta.protocol.timeline

import io.yamsergey.dta.protocol.rpc.DegradationMarker
import io.yamsergey.dta.protocol.ui.ElementRef
import io.yamsergey.dta.protocol.ui.SourceState
import io.yamsergey.dta.protocol.ui.UiCosts
import io.yamsergey.dta.protocol.ui.UiEvent
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Feature 016: the timeline. One envelope for every source (research R1): 015's [UiEvent] is
 * one payload; sources and kinds are open strings so an app's own source needs no protocol
 * change. Facet changes and causes travel inside the event that made them.
 */
object Sources {
    const val INPUT = "input"
    const val UI = "ui"
    const val SCREEN = "screen"
    const val NETWORK = "network"
    const val NAV = "nav"
    const val APP = "app"

    /** Feature 027: what DTA itself changed in the app (data writes). */
    const val DTA = "dta"

    /** Gaps, process ends, facet snapshots: the timeline's own events. */
    const val TIMELINE = "timeline"

    val BUILT_IN = listOf(INPUT, UI, SCREEN, NETWORK, NAV, APP, DTA)
}

object Kinds {
    const val CLICK = "input/click"
    /** 077 R7: a finger lift no hooked click handler took. */
    const val TOUCH = "input/touch"
    const val BACK = "input/back"
    /** Feature 064: one scroll gesture, from the drag's start until it settles. */
    const val SCROLL = "input/scroll"
    const val NETWORK_REQUEST = "network/request"
    const val NETWORK_RESPONSE = "network/response"
    const val NETWORK_FAILED = "network/failed"
    const val NAV_NAVIGATE = "nav/navigate"
    const val NAV_BACK = "nav/back"
    const val FACET_CHANGED = "facet/changed"
    const val FACET_SNAPSHOT = "facet/snapshot"
    /** The app declared that one of its events caused another, after both (`app.attrs["to"]` is the effect). */
    const val DECLARED_CAUSE = "cause/declared"
    const val GAP = "timeline/gap"
    const val PROCESS_ENDED = "timeline/process-ended"

    /** `ui/<015 kind>`, e.g. `ui/window-appeared`, `ui/toast`. */
    fun ui(kind: String) = "ui/$kind"

    /** `app/<name>`, e.g. `app/cart.removed`. */
    fun app(name: String) = "app/$name"
}

object Facets {
    const val UI_WINDOWS = "ui.windows"
    const val SCREEN_FINGERPRINT = "screen.fingerprint"
    const val NAV_DESTINATION = "nav.destination"
    const val NAV_ARGS = "nav.args"
    const val NAV_KEY = "nav.key"

    /** Facets left out of a state graph unless chosen (contract `state.graph`). */
    val NOT_DEFAULT_IN_GRAPH = setOf(NAV_ARGS, UI_WINDOWS)

    fun app(name: String) = "app.$name"

    /** The source a facet name belongs to: its first segment. */
    fun sourceOf(facet: String): String = facet.substringBefore('.')

    /**
     * The facet values at the start of [events] (features 016/017): a value's first change says
     * what it was before; a facet that never changes in [events] has its [current] value.
     */
    fun initialValues(events: List<TimelineEvent>, current: List<FacetValue>): List<FacetValue> {
        val firstChange = LinkedHashMap<String, String?>()
        for (e in events) for (c in e.facets) if (c.name !in firstChange) firstChange[c.name] = c.previous
        val byName = current.associateBy { it.name }.toMutableMap()
        for ((name, before) in firstChange) {
            byName[name] = (byName[name] ?: FacetValue(name, null, sourceOf(name), 0, 0)).copy(value = before)
        }
        return byName.values.toList()
    }
}

object CauseRules {
    const val ISSUED_DURING_CLICK = "issued-during:click"
    const val ISSUED_DURING_BACK = "issued-during:back"
    const val SAME_EXCHANGE = "same-exchange"
    const val SAME_WINDOW = "same-window"
    const val APP_DECLARED = "app-declared"
    const val APP_SCOPE = "app-scope"
    const val AFTER_RESPONSE = "after-response"
    const val WHILE_IN_FLIGHT = "while-in-flight"
    const val TEXT_MATCH = "text-match"
    /** Feature 064: issued by a coroutine launched while the click was handled, or by one it launched. */
    const val LAUNCHED_DURING_CLICK = "launched-during:click"

    fun issuedDuring(kind: String) = "issued-during:${kind.substringAfter('/')}"

    fun launchedDuring(kind: String) = "launched-during:${kind.substringAfter('/')}"
}

object Bounds {
    const val TITLE = 120
    const val FACET_VALUE = 120
    const val NAME = 64
    const val ATTRS = 8
}

@Serializable
enum class Basis {
    @SerialName("exact") EXACT,
    @SerialName("declared") DECLARED,
    @SerialName("inferred") INFERRED,
}

@Serializable
data class CauseLink(
    val from: String,
    val basis: Basis,
    val rule: String,
    val detail: String? = null,
    val declaredBy: String? = null,
    /** The far end is not in the timeline (evicted, never reported, another process). */
    val fromUnknown: Boolean = false,
)

@Serializable
data class FacetChange(
    val name: String,
    val value: String?,
    val previous: String? = null,
    val cut: Boolean = false,
)

@Serializable
enum class InputAction {
    @SerialName("click") CLICK,
    @SerialName("tap") TAP,
    @SerialName("back") BACK,
    @SerialName("scroll") SCROLL,
    /** 077 R7: a lift DTA saw and could not tie to a hooked handler. */
    @SerialName("touch") TOUCH,
}

@Serializable
data class InputPayload(
    val action: InputAction,
    val element: ElementRef? = null,
    val text: String? = null,
    @SerialName("window")
    val windowId: String? = null,
    /** `view`, `compose`, `dispatcher`, `activity`. */
    val via: String,
    /**
     * Feature 064: the pressed composable's chain, root → node, app frames only (Layout's rule,
     * 054/059), read at the tap. Null when not read or cut (see the event's completeness).
     */
    val chain: List<io.yamsergey.dta.protocol.layout.Frame>? = null,
    /** Feature 064: main-thread time of the chain read, whenever one was attempted. */
    val chainMainThreadMs: Long? = null,
    /** Feature 064: where a scroll went; only for [InputAction.SCROLL]. */
    val scroll: ScrollInfo? = null,
    /** 077 FR-021: a click whose target could not be read (no [element]); why. */
    val targetUnresolved: String? = null,
    /** 077 R7: where the finger lifted, screen pixels; only for [InputAction.TOUCH]. */
    val x: Int? = null,
    val y: Int? = null,
    /** 077 R7: false for a touch (no hooked handler ran for it); null for the others. */
    val handled: Boolean? = null,
)

/** Feature 064: one scroll gesture. The event's monoMs is the drag's start. */
@Serializable
data class ScrollInfo(
    /** When it settled: the fling ended, or the finger let go of a slow drag. */
    val endMonoMs: Long,
    /** From the position's change; null when it did not move. */
    val direction: ScrollDirection? = null,
    val from: ScrollPosition? = null,
    val to: ScrollPosition? = null,
    /** Still moving after the finger let go. */
    val fling: Boolean = false,
    /** Ended by a new touch (a touch that stops a fling is not a click). */
    val stoppedByTouch: Boolean = false,
)

@Serializable
enum class ScrollDirection {
    @SerialName("up") UP,
    @SerialName("down") DOWN,
    @SerialName("left") LEFT,
    @SerialName("right") RIGHT,
}

/** A lazy list's first visible item and the pixels scrolled into it; a plain scroll's offset alone. */
@Serializable
data class ScrollPosition(val item: Int? = null, val offset: Int)

@Serializable
enum class NetworkPhase {
    @SerialName("request") REQUEST,
    @SerialName("response") RESPONSE,
    @SerialName("failed") FAILED,
}

@Serializable
data class NetworkPayload(
    val entryId: String,
    val phase: NetworkPhase,
    val method: String? = null,
    val host: String? = null,
    /** Without query values. */
    val path: String? = null,
    val status: Int? = null,
    val durationMs: Long? = null,
    val error: String? = null,
)

@Serializable
data class NavPayload(
    /** `navigation` or `navigation3`. */
    val library: String,
    /** `navigate`, `back`, `replace`. */
    val action: String,
    val destination: String,
    val args: Map<String, String> = emptyMap(),
    val depth: Int? = null,
)

@Serializable
data class AppPayload(
    val name: String,
    val attrs: Map<String, String> = emptyMap(),
    val localId: Long = 0,
)

@Serializable
data class TimelineEvent(
    /** `<epoch>:<seq>`; host-sampled events `<session>:h<seq>` (as in 015). */
    val id: String,
    val seq: Long,
    val monoMs: Long,
    val wallMs: Long,
    val source: String,
    val kind: String,
    val title: String = "",
    val ui: UiEvent? = null,
    val input: InputPayload? = null,
    val network: NetworkPayload? = null,
    val nav: NavPayload? = null,
    val app: AppPayload? = null,
    val facets: List<FacetChange> = emptyList(),
    val causes: List<CauseLink> = emptyList(),
    /** A gap: events of [gapSource] (all when null) that were not recorded. */
    val gapCount: Int? = null,
    val gapFromMs: Long? = null,
    val gapToMs: Long? = null,
    val gapSource: String? = null,
    /** 077 FR-018: set on pause gaps in an agent's or the command line's read: the span, one gap being a span of one. */
    val gap: GapSpan? = null,
    val completeness: List<DegradationMarker> = emptyList(),
)

@Serializable
data class SourceStatus(
    val name: String,
    val state: SourceState,
    val reason: String? = null,
    val detail: String? = null,
    /** 077 R13.6: the input source's count of touches on secure windows, which are counted and never located. */
    val touchesSecure: Int? = null,
)

@Serializable
data class TimelineBoundsInfo(
    val sidekickRing: Int? = null,
    val hostBound: Int? = null,
)

@Serializable
data class TimelinePage(
    val events: List<TimelineEvent>,
    val next: String,
    val more: Boolean = false,
    val sources: List<SourceStatus> = emptyList(),
    val bounds: TimelineBoundsInfo = TimelineBoundsInfo(),
    /** Feature 065: network events of this page that Network's saved filters left out; null when none apply. */
    val saved: io.yamsergey.dta.protocol.network.SavedFiltersApplied? = null,
    /** Present iff redaction was asked (decision 2026-11-22): what was masked. */
    val redaction: io.yamsergey.dta.protocol.network.RedactionInfo? = null,
    /** 077 FR-017: the pause gaps this read left out because its kinds did not name `timeline/gap`, per cause and gap source. */
    val gapsOmitted: List<io.yamsergey.dta.protocol.answers.OmittedItem> = emptyList(),
    /** The app is not running: what this answer leaves out, in words. */
    val notRead: String? = null,
    /** 077: how to read what was left out; present with [gapsOmitted]. */
    val how: String? = null,
    /** 077 FR-019: with `compact`, one line per event (in place of [events]). */
    val lines: List<String>? = null,
    /** 077 FR-006: with `output`, the file the whole range went to (in place of [events]). */
    val file: io.yamsergey.dta.protocol.answers.FileTarget? = null,
    /** 077 FR-005 (D-216): with kinds or sources given and no event of them read, what was searched and that nothing matched. */
    val note: String? = null,
    /** D-261: with [more], how many matching events come after this page (stated in `omitted`). */
    val moreCount: Int? = null,
)

/**
 * Feature 065: the network entries Network's saved filters hide from the app's timeline now, by
 * entry id (a request and its response share one), for a view that follows the timeline live.
 * [notJudged] are timeline entries the history no longer holds.
 */
@Serializable
data class TimelineHidden(
    val saved: io.yamsergey.dta.protocol.network.SavedFiltersApplied? = null,
    val hidden: List<String> = emptyList(),
    val notJudged: List<String> = emptyList(),
)

/** The sidekick's answer to `timeline_read` (replaces 015's `UiJournalRead`). */
@Serializable
data class TimelineRead(
    val epoch: Long,
    val events: List<TimelineEvent>,
    val dropped: Int = 0,
    val lastSeq: Long = 0,
    val sources: List<SourceStatus> = emptyList(),
    val costs: TimelineCosts? = null,
    val ring: Int? = null,
    /** The current value of every facet the sidekick owns (research R10): seeds the host's table. */
    val facets: List<FacetValue> = emptyList(),
)

@Serializable
data class TimelineCosts(
    val summaries: UiCosts? = null,
    val scopes: Int = 0,
    val scopeMedianUs: Long = 0,
    val scopeMaxUs: Long = 0,
    val staleScopesDropped: Int = 0,
    val bridgeCalls: Long = 0,
)

@Serializable
data class Stale(val sinceMonoMs: Long, val reason: String)

@Serializable
data class FacetValue(
    val name: String,
    val value: String?,
    val source: String,
    val changedMonoMs: Long,
    val changedWallMs: Long,
    val changedBy: String? = null,
    val stale: Stale? = null,
    val cut: Boolean = false,
)

@Serializable
data class Disagreement(val facets: List<String>, val detail: String)

@Serializable
data class CurrentState(
    val facets: List<FacetValue>,
    val sources: List<SourceStatus>,
    val disagreements: List<Disagreement> = emptyList(),
    /** Present iff redaction was asked (decision 2026-11-22): what was masked. */
    val redaction: io.yamsergey.dta.protocol.network.RedactionInfo? = null,
)

@Serializable
enum class ChainDirection {
    @SerialName("causes") CAUSES,
    @SerialName("effects") EFFECTS,
}

@Serializable
data class ChainLink(val from: String, val to: String, val link: CauseLink)

@Serializable
enum class CutReason {
    @SerialName("evicted") EVICTED,
    @SerialName("unknown-event") UNKNOWN_EVENT,
    @SerialName("depth") DEPTH,
    @SerialName("process-boundary") PROCESS_BOUNDARY,
}

@Serializable
data class Cut(val at: String, val reason: CutReason, val detail: String? = null)

@Serializable
data class CauseChain(
    val root: TimelineEvent,
    val direction: ChainDirection,
    val nodes: List<TimelineEvent>,
    val links: List<ChainLink>,
    /** Ids of nodes with no exact or declared cause. */
    val noKnownCause: List<String> = emptyList(),
    /** Inferred candidates per node, given even when inferred links were not asked for. */
    val inferredCandidates: Map<String, Int> = emptyMap(),
    val cuts: List<Cut> = emptyList(),
    val inferredIncluded: Boolean = false,
    /** Feature 065: of [nodes], those Network's saved filters hide in the timeline ([SavedFiltersApplied.hiddenIds]). */
    val saved: io.yamsergey.dta.protocol.network.SavedFiltersApplied? = null,
    /** Present iff redaction was asked (decision 2026-11-22): what was masked. */
    val redaction: io.yamsergey.dta.protocol.network.RedactionInfo? = null,
)

@Serializable
data class StateRef(val id: String, val values: Map<String, String?>, val label: String)

@Serializable
data class StateNode(val state: StateRef, val entries: Int, val heldMs: Long, val current: Boolean = false)

@Serializable
data class Transition(
    val from: String,
    val to: String,
    val count: Int,
    /** Latest first, at most 5. */
    val triggers: List<String>,
    val causes: List<CauseLink> = emptyList(),
    val noKnownCause: Boolean = false,
    val selfLoop: Boolean = false,
)

@Serializable
data class GraphWindow(val fromMonoMs: Long, val toMonoMs: Long, val partial: Boolean = false)

@Serializable
data class StateGraph(
    val facets: List<String>,
    val unavailable: List<String> = emptyList(),
    val nodes: List<StateNode>,
    val transitions: List<Transition>,
    val current: String? = null,
    val window: GraphWindow,
    val merged: Int = 0,
    val notes: List<DegradationMarker> = emptyList(),
    /** Present iff redaction was asked (decision 2026-11-22): what was masked. */
    val redaction: io.yamsergey.dta.protocol.network.RedactionInfo? = null,
)

@Serializable
data class StatePath(
    val from: String,
    val to: String,
    val steps: List<Transition>,
    val found: Boolean,
    /** Present iff redaction was asked (decision 2026-11-22): what was masked. */
    val redaction: io.yamsergey.dta.protocol.network.RedactionInfo? = null,
)

/**
 * Feature 056: whether the app records the timeline. Off by default; the IDE (or an agent) sets it
 * per app and the app keeps it across restarts. [recording]: its sources run now (they start at the
 * app's start, or at once when switched on); [note] says what a change means for the running process.
 */
@Serializable
data class TimelineSwitch(val on: Boolean, val recording: Boolean, val note: String? = null) {
    companion object {
        const val OFF_REASON = "Timeline is off for this app: turn it on in Settings › Tools › DTA, or with dta timeline enabled on"
    }
}

/** Feature 064: how a scroll reads, the same for the sequence, the list, the CLI and MCP summaries. */
object ScrollText {
    /** `scroll ↓ 0+361 → 8+393 fling`, or `… · stopped by a touch`. */
    fun line(s: ScrollInfo): String = listOfNotNull(
        "scroll",
        s.direction?.let(::arrow),
        if (s.from != null && s.to != null) "${short(s.from)} → ${short(s.to)}" else null,
        "fling".takeIf { s.fling && !s.stoppedByTouch },
    ).joinToString(" ") + if (s.stoppedByTouch) " · stopped by a touch" else ""

    /** `item 8, 393 px into it`, or `393 px` for a plain scroll. */
    fun position(p: ScrollPosition): String = p.item?.let { "item $it, ${p.offset} px into it" } ?: "${p.offset} px"

    fun arrow(d: ScrollDirection) = when (d) {
        ScrollDirection.UP -> "↑"
        ScrollDirection.DOWN -> "↓"
        ScrollDirection.LEFT -> "←"
        ScrollDirection.RIGHT -> "→"
    }

    private fun short(p: ScrollPosition) = p.item?.let { "$it+${p.offset}" } ?: "${p.offset}"
}
