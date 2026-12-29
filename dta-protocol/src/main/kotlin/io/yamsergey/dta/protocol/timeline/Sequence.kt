package io.yamsergey.dta.protocol.timeline

import kotlinx.serialization.Serializable

/**
 * Feature 048: the timeline as one flat sequence diagram. A step is a row of it, in time order;
 * nothing is grouped by any rule (replaces 045's episodes). Feature 049: named flows highlight it.
 */
object SequenceLanes {
    const val USER = "user"
    const val APP = "app"
    const val OTHER = "other"
    const val SOCKET = "socket"

    fun host(name: String) = "host:$name"
}

/** A column of the diagram, in drawing order. */
@Serializable
data class SequenceLane(val id: String, val title: String)

@Serializable
data class SequenceStep(
    val wallMs: Long,
    /** The lane it starts from; a step with no [to] is a note on this lane. */
    val from: String,
    val to: String? = null,
    val label: String,
    /** A return: a response, a message received. */
    val back: Boolean = false,
    /** It has an exact or declared cause among the kept events. Never set from timing. */
    val linked: Boolean = false,
    val failed: Boolean = false,
    val eventId: String? = null,
    /** The Network tab's entry. */
    val entryId: String? = null,
    /** The longer text for a hover: full names, what caused it. */
    val detail: String? = null,
    /** Every search word of the query is in it. */
    val hit: Boolean = false,
    /** A process start or end, or a gap: drawn so that it cannot be missed. */
    val boundary: Boolean = false,
    /** Feature 049: the flows whose interval holds it, by time only. */
    val flows: List<String> = emptyList(),
    /** Feature 064: a tap's composable chain, root → node, app frames only (shown on hover). */
    val chain: List<io.yamsergey.dta.protocol.layout.Frame>? = null,
    /** Feature 065: Network's saved filters could not judge it: its entry is no longer kept (shown). */
    val notJudged: Boolean = false,
    /** Feature 079: a network step's pieces from its Network entry; null when the entry is no longer kept (then [label] is all there is). */
    val method: String? = null,
    val path: String? = null,
    /** The request's query as the URL holds it (masked for agents, as Network masks it); null when the URL has none. */
    val query: String? = null,
    val url: String? = null,
    val status: Int? = null,
    val durationMs: Long? = null,
    /** What the network script did to this exchange, in one sentence; null when it changed nothing. */
    val script: String? = null,
    /** A response step: the moment of its request (the step's own [wallMs] is the answer's). */
    val atMs: Long? = null,
    /** A response step: the response body's size in bytes, when known. */
    val sizeBytes: Long? = null,
)

@Serializable
data class SequencePage(
    /** Oldest first; the newest ones when [matched] is more. */
    val steps: List<SequenceStep>,
    /** Rows from the start moment, before the query's filter words. */
    val total: Int,
    val lanes: List<SequenceLane>,
    /** Rows left after the filter words. */
    val matched: Int = total,
    /** Rows before the start moment, left out. */
    val beforeStart: Int = 0,
    /** Rows among [steps] holding every search word. */
    val hits: Int = 0,
    val socketMessages: Int = 0,
    /** Times are told from here. */
    val startWallMs: Long = 0,
    val sources: List<SourceStatus> = emptyList(),
    /** Feature 079: why requests show without their queries, status and script (the entries could not be read); null when they were. */
    val queriesNote: String? = null,
    /** Why socket messages are missing or incomplete; null when they are all here. */
    val socketsNote: String? = null,
    /** Feature 049: oldest first; only the one asked for when [onlyFlow] is set. */
    val flows: List<SequenceFlow> = emptyList(),
    /** The rows are this flow's only. */
    val onlyFlow: String? = null,
    /** Why stored flows could not be read. */
    val flowsNote: String? = null,
    /** The app is not running: what this answer leaves out, in words. */
    val notRead: String? = null,
    /** Feature 065: what Network's saved filters hid (network rows only); null when none apply. */
    val saved: io.yamsergey.dta.protocol.network.SavedFiltersApplied? = null,
    /** 077 FR-017: the pause gaps left out because the kinds did not name `timeline/gap`, per cause and gap source. */
    val gapsOmitted: List<io.yamsergey.dta.protocol.answers.OmittedItem> = emptyList(),
    /** 077: how to read what was left out; present with [gapsOmitted]. */
    val how: String? = null,
    /** 077 FR-006: with `output`, the file the whole sequence went to (in place of [steps]). */
    val file: io.yamsergey.dta.protocol.answers.FileTarget? = null,
    /** Present iff redaction was asked (decision 2026-11-22): what was masked. */
    val redaction: io.yamsergey.dta.protocol.network.RedactionInfo? = null,
    /** 077 FR-002 (D-233): with filters given and no step left, what was searched and that nothing matched. */
    val note: String? = null,
)
