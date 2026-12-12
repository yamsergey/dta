package io.yamsergey.dta.daemon.timeline

import io.yamsergey.dta.protocol.timeline.GapClass
import io.yamsergey.dta.protocol.timeline.GapSpan
import io.yamsergey.dta.protocol.timeline.Kinds
import io.yamsergey.dta.protocol.timeline.Sources
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import java.util.IdentityHashMap

/**
 * 077 R6 / FR-018: pause gaps that follow each other with the same cause and gap source, with no other event of that source
 * between them in the unfiltered stream, are one span at read time. Nothing is changed in what is kept.
 */
object GapSpans {
    private class Key(val cause: String, val source: String) {
        override fun equals(other: Any?) = other is Key && other.cause == cause && other.source == source
        override fun hashCode() = cause.hashCode() * 31 + source.hashCode()
    }

    /** Each pause gap of [stream] (oldest first) mapped to the gaps it is a span with, itself included, in order. */
    fun group(stream: List<TimelineEvent>): IdentityHashMap<TimelineEvent, List<TimelineEvent>> {
        val out = IdentityHashMap<TimelineEvent, List<TimelineEvent>>()
        val open = HashMap<Key, ArrayList<TimelineEvent>>()
        for (e in stream) {
            if (GapClass.of(e) == GapClass.PAUSE) {
                val key = Key(GapClass.causeOf(e) ?: "", e.gapSource ?: Sources.TIMELINE)
                val members = open.getOrPut(key) { ArrayList() }
                members += e
                out[e] = members
                continue
            }
            when {
                // A loss gap ends the spans of its source (all of them when it names none); so does a process end.
                e.kind == Kinds.GAP -> if (e.gapSource == null) open.clear() else open.keys.removeAll { it.source == e.gapSource }
                e.source == Sources.TIMELINE -> open.clear()
                else -> open.keys.removeAll { it.source == e.source }
            }
        }
        return out
    }

    /** One event for [members] (at least one): the first's id, its `gap` from the first's start to the last's end. */
    fun merged(members: List<TimelineEvent>): TimelineEvent {
        val first = members.first()
        val from = first.gapFromMs ?: first.wallMs
        val to = members.last().let { it.gapToMs ?: it.wallMs }
        val span = GapSpan(GapClass.causeOf(first) ?: "", from, to, members.size)
        return if (members.size == 1) first.copy(gap = span) else first.copy(gap = span, gapFromMs = from, gapToMs = to)
    }
}
