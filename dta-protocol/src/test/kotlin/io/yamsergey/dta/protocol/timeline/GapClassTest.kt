package io.yamsergey.dta.protocol.timeline

import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 077 R6 (T016): every gap cause declares whether it only says observation paused or says data was lost. */
class GapClassTest {
    private fun gap(cause: String?, source: String = Sources.UI) = TimelineEvent(
        "7:1", 1, 1, 1_000, Sources.TIMELINE, Kinds.GAP, gapSource = source,
        completeness = listOfNotNull(cause?.let { DegradationMarker("x", "$it: why") }),
    )

    @Test
    fun `only the UI comparison back-off is a pause, the losses are losses`() {
        assertEquals(GapClass.PAUSE, GapClass.ofCause(DegradationCodes.UI_BACKED_OFF))
        assertEquals(GapClass.LOSS, GapClass.ofCause(DegradationCodes.UI_EVENTS_DROPPED))
        assertEquals(GapClass.LOSS, GapClass.ofCause(DegradationCodes.UI_HISTORY_EVICTED))
        assertEquals(GapClass.LOSS, GapClass.ofCause(DegradationCodes.TIMELINE_RATE_DROPPED))
    }

    @Test
    fun `a gap event is classed by the cause its marker names, anything else is not a gap`() {
        assertEquals(GapClass.PAUSE, GapClass.of(gap(DegradationCodes.UI_BACKED_OFF)))
        assertEquals(GapClass.LOSS, GapClass.of(gap(DegradationCodes.UI_EVENTS_DROPPED)))
        assertEquals(DegradationCodes.UI_BACKED_OFF, GapClass.causeOf(gap(DegradationCodes.UI_BACKED_OFF)))
        assertNull(GapClass.of(TimelineEvent("7:2", 2, 2, 2, Sources.INPUT, Kinds.CLICK)))
        assertNull(GapClass.causeOf(TimelineEvent("7:2", 2, 2, 2, Sources.INPUT, Kinds.CLICK)))
    }

    @Test
    fun `a gap whose cause is unknown or not stated is a loss, so it always comes`() {
        assertEquals(GapClass.LOSS, GapClass.of(gap("some-new-cause")))
        assertEquals(GapClass.LOSS, GapClass.of(gap(null)))
    }

    /**
     * The catalog test: a new gap cause must declare its class. The codes of the journal (015) and the timeline (016) are where
     * gaps come from; each is either classed in [GapClass.causes] or named here as not a gap cause.
     */
    @Test
    fun `every journal and timeline code is classed as a gap cause or named as none`() {
        val notGaps = setOf(
            DegradationCodes.UI_NOT_SETTLED, DegradationCodes.UI_SECURE_WINDOW, DegradationCodes.UI_CONTENT_TRUNCATED,
            DegradationCodes.UI_NOT_CONNECTED, DegradationCodes.UI_FIELD_UNREADABLE,
            DegradationCodes.TIMELINE_REJECTED_CAUSE, DegradationCodes.TIMELINE_VALUE_CUT, DegradationCodes.TIMELINE_CHAIN_CUT,
            DegradationCodes.STATE_FACET_UNAVAILABLE, DegradationCodes.STATE_WINDOW_PARTIAL, DegradationCodes.STATE_SHORT_MERGED,
        )
        val codes = DegradationCodes::class.java.declaredFields
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { it.get(null) as String }
            .filter { it.startsWith("ui-") || it.startsWith("timeline-") || it.startsWith("state-") }
        assertTrue(codes.size >= 12, "the reflection found the codes: $codes")
        val unclassed = codes.filter { it !in GapClass.causes && it !in notGaps }
        assertTrue(unclassed.isEmpty(), "declare a GapClass for these gap causes, or list them as not gaps here: $unclassed")
        assertTrue(GapClass.causes.keys.all { it in codes }, "a class for a code that does not exist: ${GapClass.causes.keys - codes.toSet()}")
    }
}
