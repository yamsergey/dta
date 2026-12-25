package io.yamsergey.dta.protocol.layout

/** Shared layout tree schema — one model for all capture sources (sidekick
 * views/compose + daemon fallback), spoken by both sides and future clients. */

import io.yamsergey.dta.protocol.rpc.DegradationMarker
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/** Enumerable degradation reason codes (research D8) so "zero silent
 * degradation" (SC-004) is testable against a fixed vocabulary. */
object DegradationCodes {
    const val COMPOSE_TOOLING_ABSENT = "compose-tooling-absent"
    const val COMPOSE_TOOLING_VERSION_SKEW = "compose-tooling-version-skew"
    const val COMPOSE_ENRICHMENT_FAILED = "compose-enrichment-failed"
    const val COMPOSE_FIRST_FRAME_PENDING = "compose-first-frame-pending"
    const val DEPTH_CAP_REACHED = "depth-cap-reached"
    const val WINDOW_LOST_MID_CAPTURE = "window-lost-mid-capture"
    const val LEGACY_ROOT_DISCOVERY = "legacy-root-discovery"

    // Feature 003 (research R5).
    const val COMPOSE_DETAIL_REDUCED = "compose-detail-reduced"
    const val COMPOSE_SOURCE_INFO_MISSING = "compose-source-info-missing"
    /** Feature 054: calls whose package is not among the app's packages (counted in the reason). */
    const val COMPOSE_CALL_PACKAGES_UNKNOWN = "compose-call-packages-unknown"
    /** Feature 054: the app's packages could not be read (or not yet); calls classified by a fixed list. */
    const val COMPOSE_PACKAGES_UNREADABLE = "compose-packages-unreadable"
    const val FILTER_NEEDS_RICHER_DETAIL = "filter-needs-richer-detail"

    // Feature 004 (data-model §Degradation codes).
    const val NETWORK_HOOKS_UNAVAILABLE = "network-hooks-unavailable"
    const val NETWORK_LIBRARY_UNAVAILABLE = "network-library-unavailable"
    /** Feature 019: a library is captured only in part (some of its events); the capability names which. */
    const val NETWORK_LIBRARY_PARTIAL = "network-library-partial"
    const val NETWORK_HISTORY_EVICTED = "network-history-evicted"
    const val NETWORK_HISTORY_NOT_PERSISTED = "network-history-not-persisted"
    /** Feature 081: the earlier runs are still being read by the app; the answer holds what is ready (this run). */
    const val NETWORK_HISTORY_LOADING = "network-history-loading"
    const val NETWORK_EVENTS_DROPPED = "network-events-dropped"
    const val NETWORK_INITIATOR_MISSING = "network-initiator-missing"
    const val NETWORK_BODY_INCOMPLETE = "network-body-incomplete"
    const val NETWORK_REDACTION_WITHHELD = "network-redaction-withheld"
    /** Feature 040: the app answers the list itself (no storage): search, host: and -exclusions are not applied. */
    const val NETWORK_SEARCH_UNAVAILABLE = "network-search-unavailable"

    // Feature 005.
    const val NETWORK_SCRIPT_UNAVAILABLE = "network-script-unavailable"
    const val NETWORK_SCRIPT_NOT_PERSISTED = "network-script-not-persisted"

    // Feature 014 (data-model §Statements).
    const val SCREEN_BLOCKED = "screen-blocked"
    const val SCREEN_NOT_TAKEN = "screen-not-taken"
    const val SCREEN_LOCKED = "screen-locked"
    const val SCREEN_OFF = "screen-off"
    const val SCREEN_CHANGED_DURING_CAPTURE = "screen-changed-during-capture"
    const val SCREEN_SCALED = "screen-scaled"
    const val SCREEN_NOT_ALIGNED = "screen-not-aligned"
    const val SCREEN_DISPLAY_UNKNOWN = "screen-display-unknown"

    /** Feature 081: windows of the app that are visible but not in the image the app took itself. */
    const val SCREEN_WINDOWS_MISSING = "screen-windows-missing"

    // Feature 015 (journal of short-lived UI).
    const val UI_NOT_SETTLED = "ui-not-settled"
    const val UI_SECURE_WINDOW = "ui-secure-window"
    const val UI_CONTENT_TRUNCATED = "ui-content-truncated"
    const val UI_EVENTS_DROPPED = "ui-events-dropped"
    const val UI_BACKED_OFF = "ui-backed-off"
    const val UI_NOT_CONNECTED = "ui-not-connected"
    const val UI_FIELD_UNREADABLE = "ui-field-unreadable"
    const val UI_HISTORY_EVICTED = "ui-history-evicted"

    // Feature 016 (timeline, causes and state).
    const val TIMELINE_REJECTED_CAUSE = "timeline-rejected-cause"
    const val TIMELINE_VALUE_CUT = "timeline-value-cut"
    const val TIMELINE_RATE_DROPPED = "timeline-rate-dropped"
    const val TIMELINE_CHAIN_CUT = "timeline-chain-cut"
    const val STATE_FACET_UNAVAILABLE = "state-facet-unavailable"
    const val STATE_WINDOW_PARTIAL = "state-window-partial"
    const val STATE_SHORT_MERGED = "state-short-merged"

    // Feature 064 (a tap's composable chain).
    const val TAP_CHAIN_UNAVAILABLE = "tap-chain-unavailable"
    const val TAP_CHAIN_PARTIAL = "tap-chain-partial"
}

/** How much of the composition a Compose host contributes, ordered by
 * richness (declaration order = comparison order). */
@Serializable
enum class DetailLevel {
    /** Semantics tree only (feature 002). */
    @SerialName("semantic") SEMANTIC,
    /** Plus layout-only composables (containers) from tooling data. */
    @SerialName("layout") LAYOUT,
    /** Plus a root-to-node call chain on every Compose node. */
    @SerialName("composition") COMPOSITION,
}

/** delivered is the minimum level actually served across Compose hosts. */
@Serializable
data class DetailInfo(val requested: DetailLevel, val delivered: DetailLevel)

/** Where a Compose node came from: the semantics tree, or tooling data only
 * (a layout-only container). */
@Serializable
enum class Provenance {
    @SerialName("semantics") SEMANTICS,
    @SerialName("tooling") TOOLING,
}

/** One composable in a call chain, ordered root → node. library is set only
 * on framework frames (present only when frameworkFrames was requested). */
@Serializable
data class Frame(
    val name: String,
    val sourceFile: String? = null,
    val lineNumber: Int? = null,
    val library: Boolean? = null,
    /** Feature 054: the call's package, when found among the app's packages. */
    val packageName: String? = null,
    /** Feature 054: true when the package could not be told (neither app nor library). */
    val unknownOrigin: Boolean? = null,
) {
    constructor(name: String, sourceFile: String?, lineNumber: Int?, library: Boolean) :
        this(name, sourceFile, lineNumber, library.takeIf { it })
}

@Serializable
enum class CaptureSource {
    @SerialName("sidekick") SIDEKICK,
    @SerialName("uiautomator") UIAUTOMATOR,
}

@Serializable
enum class WindowType {
    @SerialName("application") APPLICATION,
    @SerialName("dialog") DIALOG,
    @SerialName("popup") POPUP,
    @SerialName("system") SYSTEM,
    @SerialName("unknown") UNKNOWN,
}

@Serializable
enum class Interaction {
    @SerialName("clickable") CLICKABLE,
    @SerialName("focusable") FOCUSABLE,
    @SerialName("scrollable") SCROLLABLE,
    @SerialName("long_clickable") LONG_CLICKABLE,
}

@Serializable
enum class Visibility {
    @SerialName("visible") VISIBLE,
    @SerialName("invisible") INVISIBLE,
}

@Serializable
data class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Int get() = width * height
}

/** Four corners (x,y ×4) of a transformed node's rendered outline. */
@Serializable
data class Quad(
    val x0: Float, val y0: Float,
    val x1: Float, val y1: Float,
    val x2: Float, val y2: Float,
    val x3: Float, val y3: Float,
)

@Serializable
data class Parameter(
    val name: String,
    val value: String,
    val type: String,
    /** The value was cut at its bound (feature 018). */
    val cut: Boolean = false,
    /** The caller did not pass it (listed at the composition level only, feature 018). */
    val default: Boolean = false,
)

@Serializable
data class Screen(
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
    val activity: String? = null,
)

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@JsonClassDiscriminator("kind")
sealed interface Node {
    val id: Long?
    val bounds: Rect
    val text: String?
    val contentDescription: String?
    val interactions: List<Interaction>
    val enabled: Boolean
    val children: List<Node>
    val degraded: List<DegradationMarker>?

    /** 077 FR-012: in an overview, how many children the node has and how many nodes its subtree holds (itself included). */
    val childCount: Int?
    val subtreeSize: Int?

    /** 077: true when the node's children are not in this answer; open them with `node=<id>`. */
    val childrenOmitted: Boolean?
}

/** id source: View.uniqueDrawingId (API 29+); stable across unchanged screens. */
@Serializable
@SerialName("view")
data class ViewNode(
    override val id: Long? = null,
    override val bounds: Rect,
    val className: String,
    val resourceId: String? = null,
    override val text: String? = null,
    val hint: String? = null,
    override val contentDescription: String? = null,
    override val interactions: List<Interaction> = emptyList(),
    override val enabled: Boolean = true,
    val visibility: Visibility = Visibility.VISIBLE,
    val renderOutline: Quad? = null,
    override val children: List<Node> = emptyList(),
    override val degraded: List<DegradationMarker>? = null,
    override val childCount: Int? = null,
    override val subtreeSize: Int? = null,
    override val childrenOmitted: Boolean? = null,
) : Node

/** id source: SemanticsNode id, or for tooling containers the layout node's
 * semanticsId (same id space). name/sourceFile/lineNumber/parameters/library
 * are Tier-2 enrichment — all-or-none, null when enrichment absent.
 * visible null = visible; callChain only at composition level. */
@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@SerialName("compose")
data class ComposeNode(
    override val id: Long? = null,
    override val bounds: Rect,
    val name: String? = null,
    val role: String? = null,
    val testTag: String? = null,
    override val text: String? = null,
    override val contentDescription: String? = null,
    override val interactions: List<Interaction> = emptyList(),
    override val enabled: Boolean = true,
    val sourceFile: String? = null,
    val lineNumber: Int? = null,
    val library: Boolean? = null,
    /** Feature 054: the call site's package, when found among the app's packages. */
    val packageName: String? = null,
    /** Feature 054: true when the call site's package could not be told (neither app nor library). */
    val unknownOrigin: Boolean? = null,
    val parameters: List<Parameter>? = null,
    /** Feature 018: another node of the same call carries the parameters — this one's id. */
    val sameCallAs: Long? = null,
    /** Feature 018: how many of the call's parameters are at their defaults and not listed. */
    val defaultParameters: Int? = null,
    /** Feature 018: the call this node belongs to, within one capture; never on the wire. */
    @kotlinx.serialization.Transient val callKey: Int? = null,
    @EncodeDefault val provenance: Provenance = Provenance.SEMANTICS,
    val visible: Boolean? = null,
    val callChain: List<Frame>? = null,
    override val children: List<Node> = emptyList(),
    override val degraded: List<DegradationMarker>? = null,
    /** 077 FR-014: [callChain] is the full chain (the first node of an answer's subtree). Without it the chain is the frames added since the nearest ancestor with a chain; empty means "same as the ancestor's". */
    val chainBase: Boolean? = null,
    /** 077 R5: only when the chain does not extend the ancestor's: how many of the ancestor's frames it keeps before [callChain]. */
    val chainKeep: Int? = null,
    /** 077 FR-015: the chain was filtered to the requested packages. */
    val chainFiltered: Boolean? = null,
    override val childCount: Int? = null,
    override val subtreeSize: Int? = null,
    override val childrenOmitted: Boolean? = null,
) : Node

/** Fallback nodes carry no id guarantee (uiautomator has no stable identity). */
@Serializable
@SerialName("fallback")
data class FallbackNode(
    override val id: Long? = null,
    override val bounds: Rect,
    val className: String,
    val resourceId: String? = null,
    override val text: String? = null,
    override val contentDescription: String? = null,
    override val interactions: List<Interaction> = emptyList(),
    override val enabled: Boolean = true,
    val checked: Boolean? = null,
    val selected: Boolean? = null,
    override val children: List<Node> = emptyList(),
    override val degraded: List<DegradationMarker>? = null,
    override val childCount: Int? = null,
    override val subtreeSize: Int? = null,
    override val childrenOmitted: Boolean? = null,
) : Node

@Serializable
data class Window(
    val title: String? = null,
    val type: WindowType,
    val zOrder: Int,
    val root: Node,
)

@Serializable
data class AncestorRef(
    val kind: String,
    val label: String,
    val id: Long? = null,
    val bounds: Rect,
)

@Serializable
data class Match(
    val window: Int,
    val node: Node,
    val ancestors: List<AncestorRef> = emptyList(),
)

@Serializable
data class LayoutCapture(
    val screen: Screen,
    val source: CaptureSource,
    val windows: List<Window>,
    val fallbackReason: String? = null,
    val foregroundMismatch: String? = null,
    val degraded: List<DegradationMarker>? = null,
    val filtersApplied: Boolean = false,
    val matches: List<Match>? = null,
    val detail: DetailInfo? = null,
    /** Feature 014: the screen as the host saw it, when asked for. */
    val screenImage: ScreenImage? = null,
    /** Feature 014: every window on the display, topmost first, when the screen was asked for. */
    val screenWindows: List<ScreenWindow>? = null,
    /** Feature 057: how long the capture ran on the app's main thread; null when not measured (fallback, older DTA). */
    val mainThreadMs: Long? = null,
    /** D-307: the device's own time (elapsedRealtime, the clock of [LayoutChanged.at]) at the end of the read of the screen; null when the capture has none (uiautomator). A change signalled at or before it is covered by this capture. */
    val lookedAtMs: Long? = null,
    /** 077 FR-004: what this answer left out and how to get it; present only when something was left out. */
    val omitted: List<io.yamsergey.dta.protocol.answers.OmittedItem>? = null,
    val how: String? = null,
    /** 077 FR-013: the capture this answer was read from (the asking client's own). */
    val capture: CaptureInfo? = null,
)

/** 077 FR-013: which capture an overview or an opening came from; ids are opened against it. */
@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class CaptureInfo(
    /** ISO-8601 instant, millisecond precision. */
    val taken: String,
    /** `yours`: the asking client's own capture. */
    @EncodeDefault val owner: String = "yours",
)

@Serializable
enum class ScreenImageState {
    @SerialName("present") PRESENT,
    /** A secure window is visible: the picture would not show the screen. */
    @SerialName("blocked") BLOCKED,
    @SerialName("not-taken") NOT_TAKEN,
}

@Serializable
enum class AlignmentKind {
    @SerialName("aligned") ALIGNED,
    @SerialName("offset") OFFSET,
    @SerialName("scaled") SCALED,
    @SerialName("not-aligned") NOT_ALIGNED,
}

/** How node bounds land on the image: image px = (bounds + (dx, dy)) × scale. */
@Serializable
data class Alignment(
    val kind: AlignmentKind,
    val dx: Int = 0,
    val dy: Int = 0,
    val scale: Float = 1f,
    val reason: String? = null,
)

/** The screen image taken by the host around the tree (research R1–R3). */
@Serializable
data class ScreenImage(
    val state: ScreenImageState,
    val widthPx: Int? = null,
    val heightPx: Int? = null,
    val displayId: Int? = null,
    /** 0..3 quarter turns, as the system reports it. */
    val rotation: Int? = null,
    val takenAtMs: Long? = null,
    val alignment: Alignment? = null,
    val format: String = "png",
    /** Base64 PNG, inline mode. */
    val data: String? = null,
    /** File mode: the PNG was written here instead. */
    val file: io.yamsergey.dta.protocol.answers.FileTarget? = null,
    /** Downscale applied for a bounded surface (MCP). */
    val scale: Float? = null,
    val reason: String? = null,
)

@Serializable
enum class ScreenWindowKind {
    @SerialName("activity") ACTIVITY,
    @SerialName("dialog") DIALOG,
    @SerialName("popup") POPUP,
    @SerialName("toast") TOAST,
    @SerialName("keyboard") KEYBOARD,
    @SerialName("system") SYSTEM,
    @SerialName("other-app") OTHER_APP,
}

/** One window on the display at the moment of the capture, the app's or not. */
@Serializable
data class ScreenWindow(
    val name: String,
    val owner: String? = null,
    val app: Boolean,
    val kind: ScreenWindowKind,
    /** The system's window type, verbatim (`BASE_APPLICATION`, `TOAST`, …). */
    val type: String,
    val bounds: Rect,
    val secure: Boolean = false,
    /** 0 is the topmost. */
    val zOrder: Int,
    /** Index into [LayoutCapture.windows] when this window is in the tree. */
    val treeWindow: Int? = null,
    /**
     * D-208: where the window takes touches when that is smaller than [bounds] (the keyboard's frame is the
     * whole screen, its touchable region the keys); null when it takes touches over all of [bounds].
     */
    val touchable: List<Rect>? = null,
)
