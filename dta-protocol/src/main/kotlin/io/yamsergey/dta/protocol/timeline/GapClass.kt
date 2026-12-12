package io.yamsergey.dta.protocol.timeline

import io.yamsergey.dta.protocol.layout.DegradationCodes
import kotlinx.serialization.Serializable

/**
 * 077 R6: what a gap in the timeline means. A [PAUSE] only says observation paused (the UI comparison backed off while a
 * screen kept redrawing); nothing the app did is lost, so a request that names its kinds may leave it out. A [LOSS] says data
 * was lost (events dropped, evicted, over the rate) and always comes. A new gap cause must declare its class here; a catalog
 * test fails a cause that does not. A cause that is not named is a loss, so it always comes.
 */
enum class GapClass {
    PAUSE,
    LOSS,
    ;

    companion object {
        /** Every gap cause (a [DegradationCodes] value) and its class. */
        val causes: Map<String, GapClass> = mapOf(
            DegradationCodes.UI_BACKED_OFF to PAUSE,
            DegradationCodes.UI_EVENTS_DROPPED to LOSS,
            DegradationCodes.UI_HISTORY_EVICTED to LOSS,
            DegradationCodes.TIMELINE_RATE_DROPPED to LOSS,
        )

        fun ofCause(cause: String?): GapClass = causes[cause] ?: LOSS

        /** The cause a gap event names in its marker (`<cause>: <why>`); null for an event that is not a gap or names none. */
        fun causeOf(e: TimelineEvent): String? {
            if (e.kind != Kinds.GAP) return null
            val named = (e.completeness + e.ui?.completeness.orEmpty()).mapNotNull { it.reason.substringBefore(':', "").trim().ifEmpty { null } }
            return named.firstOrNull { it in causes } ?: named.firstOrNull()
        }

        /** The class of a gap event; null for an event that is not a gap. */
        fun of(e: TimelineEvent): GapClass? = if (e.kind == Kinds.GAP) ofCause(causeOf(e)) else null
    }
}

/** 077 FR-018: consecutive pause gaps of one cause and gap source, read as one: from the first's start to the last's end. */
@Serializable
data class GapSpan(val cause: String, val from: Long, val to: Long, val count: Int)
